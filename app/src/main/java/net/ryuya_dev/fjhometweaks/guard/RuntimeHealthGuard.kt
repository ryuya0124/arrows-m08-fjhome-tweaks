package net.ryuya_dev.fjhometweaks.guard

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 未取得値はゼロと区別する。メモリ量の単位は KiB。 */
internal data class HealthSample(
    val available: Long? = null,
    val swapTotal: Long? = null,
    val swapFree: Long? = null,
    val lowMemory: Boolean = false,
    val fdCount: Int? = null,
    val fdLimit: Long? = null,
    val heapRatio: Double? = null,
    val tooManyFiles: Boolean = false,
)

internal enum class Health { NORMAL, PRESSURE, STOPPED }

/** プロセス単位の一時停止。欠測中は回復時間を積み上げない。 */
internal class HealthPolicy(initiallyStopped: Boolean = false) {
    var status = if (initiallyStopped) Health.STOPPED else Health.NORMAL
        private set
    private var baseline: Int? = null
    private var previousCount: Int? = null
    private var highHeapSamples = 0
    private var recoveredSince: Long? = null

    fun update(sample: HealthSample, nowMs: Long): Health {
        val count = sample.fdCount
        val limit = sample.fdLimit?.takeIf { it > 0 }
        if (count != null && baseline == null) baseline = count
        val ratio = if (count != null && limit != null) count.toDouble() / limit else null
        val surge = count != null && count - (baseline ?: count) >= 256
        val growing = count != null && count - (previousCount ?: count) >= 256
        previousCount = count ?: previousCount
        val memory = sample.available
        val swapLow = sample.swapTotal != null && sample.swapTotal > 0 && sample.swapFree != null &&
            sample.swapFree.toDouble() / sample.swapTotal < 0.15
        val criticalMemory = sample.lowMemory || (memory != null &&
            (memory < 256 * 1024 || (memory < 512 * 1024 && swapLow)))
        val heap = sample.heapRatio
        highHeapSamples = if (heap != null && heap > 0.92) highHeapSamples + 1 else 0
        val stop = sample.tooManyFiles || criticalMemory || highHeapSamples >= 3 ||
            (ratio != null && (ratio > 0.8 || (surge && ratio > 0.6)))
        val pressure = (memory != null && memory < 512 * 1024) ||
            (heap != null && heap >= 0.85) || (ratio != null && ratio > 0.6) || growing
        val recovered = !stop && memory != null && memory >= 1024 * 1024 &&
            ratio != null && ratio <= 0.6 && heap != null && heap < 0.85
        if (!recovered || status != Health.STOPPED) recoveredSince = null
        else if (recoveredSince == null) recoveredSince = nowMs
        status = when {
            stop -> Health.STOPPED
            status == Health.STOPPED && nowMs - (recoveredSince ?: nowMs) < 30_000L -> Health.STOPPED
            pressure -> Health.PRESSURE
            else -> Health.NORMAL
        }
        return status
    }
}

internal fun parseMemory(lines: Sequence<String>): Map<String, Long> = buildMap {
    for (line in lines) {
        val key = line.substringBefore(':')
        if (key != "MemAvailable" && key != "SwapTotal" && key != "SwapFree") continue
        val value = line.substringAfter(':').trim().removeSuffix("kB").trim().toLongOrNull()
        if (value != null && value >= 0) put(key, value)
    }
}

internal fun parseFdLimit(lines: Sequence<String>): Long? =
    lines.firstOrNull { it.startsWith("Max open files") }
        ?.removePrefix("Max open files")?.trim()?.takeWhile(Char::isDigit)
        ?.toLongOrNull()?.takeIf { it > 0 }

internal fun isFdExhausted(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any {
        (it is ErrnoException && it.errno == OsConstants.EMFILE) ||
            it.message?.contains("EMFILE") == true ||
            it.message?.contains("too many open files", ignoreCase = true) == true
    }

private fun sampleHealth(context: () -> Context?): HealthSample {
    var exhausted = false
    fun <T> read(action: () -> T): T? = try {
        action()
    } catch (error: Throwable) {
        if (error is OutOfMemoryError) throw error
        if (isFdExhausted(error)) exhausted = true
        null
    }
    val memory = read { File("/proc/meminfo").bufferedReader().use { parseMemory(it.lineSequence()) } }
    val limit = read { File("/proc/self/limits").bufferedReader().use { parseFdLimit(it.lineSequence()) } }
    // File.list は失敗理由を返さないので、例外を取得できるストリームで数える。
    val count = read { Files.newDirectoryStream(File("/proc/self/fd").toPath()).use { it.count() } }
    val runtime = Runtime.getRuntime()
    val maxMem = runtime.maxMemory()
    val heap = if (maxMem > 0L) {
        ((runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L).toDouble() / maxMem).coerceIn(0.0, 1.0)
    } else null
    val info = if (exhausted) null else read {
        val manager = context()?.getSystemService(ActivityManager::class.java) ?: return@read null
        ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
    }
    return HealthSample(
        available = memory?.get("MemAvailable") ?: info?.availMem?.takeIf { it > 0 }?.div(1024),
        swapTotal = memory?.get("SwapTotal"),
        swapFree = memory?.get("SwapFree"),
        lowMemory = info?.lowMemory == true,
        fdCount = count,
        fdLimit = limit,
        heapRatio = heap,
        tooManyFiles = exhausted,
    )
}

/** 検査は専用スレッドで直列実行し、フック入口は公開済みフラグだけを読む。 */
class RuntimeHealthGuard {
    private val started = AtomicBoolean(false)
    @Volatile private var retired = false
    @Volatile private var status = Health.NORMAL
    @Volatile internal var pauses = 0
        private set
    // メモリの回復で Vector の停止を解除しない。
    @Volatile internal var vectorBlocked = false
        set(value) {
            if (value && !field) pauses++
            field = value
        }
    internal val intervalSeconds get() = if (status == Health.NORMAL || vectorBlocked) 10L else 2L
    internal val tripped get() = retired || status != Health.NORMAL
    internal val memoryStopped get() = status == Health.STOPPED
    val bypass get() = vectorBlocked || retired || memoryStopped
    val suppressWork get() = vectorBlocked || tripped

    fun retire() {
        retired = true
    }

    internal fun start(
        scheduler: ScheduledExecutorService,
        context: () -> Context?,
        initiallyStopped: Boolean,
        transitionLock: Any = this,
        onSample: () -> Unit = {},
        onChange: (Health) -> Unit,
    ) {
        if (retired || !started.compareAndSet(false, true)) return
        val policy = HealthPolicy(initiallyStopped)
        status = policy.status
        val monitor = object : Runnable {
            override fun run() {
                if (retired) return
                try {
                    val sample = runCatching { sampleHealth(context) }.getOrElse {
                        HealthSample(tooManyFiles = it is OutOfMemoryError || isFdExhausted(it))
                    }
                    val next = policy.update(sample, SystemClock.elapsedRealtime())
                    synchronized(transitionLock) {
                        if (!retired && next != status) {
                            status = next
                            if (next == Health.STOPPED) pauses++
                            runCatching { onChange(next) }
                        } else if (!retired && !memoryStopped) {
                            runCatching { onSample() }
                        }
                    }
                } finally {
                    if (!retired) runCatching {
                        scheduler.schedule(this, intervalSeconds, TimeUnit.SECONDS)
                    }
                }
            }
        }
        scheduler.execute(monitor)
    }
}
