package net.ryuya_dev.fjhometweaks.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import io.github.libxposed.service.XposedService
import java.io.File
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.ServerGeneration
import net.ryuya_dev.fjhometweaks.guard.VectorBaseline
import net.ryuya_dev.fjhometweaks.guard.VectorReport
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyGate
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState

/** 管理画面の直列ワーカー専用。保存済みの正常判定だけで操作を許可しない。 */
internal object VectorDiagnostics {
    private var last = Record()

    data class Result(val state: VectorSafetyState, val report: VectorReport? = null)
    data class Probe(val report: VectorReport? = null, val rootUnavailable: Boolean = false)
    data class Record(val report: VectorReport? = null, val baseline: VectorBaseline? = null) {
        fun save(prefs: SharedPreferences): Boolean = runCatching {
            val editor = prefs.edit()
            if (report == null) editor.remove(VectorSafetyGate.KEY)
            else editor.putString(VectorSafetyGate.KEY, report.encode())
            if (baseline == null) editor.remove(VectorSafetyGate.BASELINE_KEY)
            else editor.putString(VectorSafetyGate.BASELINE_KEY, baseline.encode())
            editor.commit()
        }.getOrDefault(false)
    }

    private fun read(prefs: SharedPreferences) = Record(
        VectorReport.parse(prefs.getString(VectorSafetyGate.KEY, null)),
        VectorBaseline.parse(prefs.getString(VectorSafetyGate.BASELINE_KEY, null)),
    )

    fun inspect(context: Context, service: XposedService?): Result {
        check(Looper.myLooper() != Looper.getMainLooper())
        val local = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("vector_safety", Context.MODE_PRIVATE)
        val remote = runCatching { service?.getRemotePreferences(TweaksConfig.PREFS_GROUP) }.getOrNull()
        val shared = runCatching { remote?.let(::read) }.getOrNull()
        val saved = listOfNotNull(last, read(local), shared)
        // 同じ結果でも再検査の完了をホストへ配信し、途中終了時の正常判定の再利用も防ぐ。
        if (shared?.report?.state == VectorSafetyState.HEALTHY) {
            runCatching { remote?.edit()?.remove(VectorSafetyGate.KEY)?.commit() }
        }
        val stamp = VectorBaseline.bootStamp(::readProperty)
        val before = ServerGeneration.current(::readProperty)
        val probe = runCatching { probe(context) }.getOrDefault(Probe())
        val server = ServerGeneration.current(::readProperty) ?: probe.report?.server
        last = resolve(saved, stamp, before, server, probe.report)
        val state = VectorSafetyGate.state(server, last.report, last.baseline?.server,
            rootUnavailable = probe.rootUnavailable)
        val persisted = last.save(local)
        // 読み出せなかった共有記録を正常判定で上書きしない。
        val published = service == null || (remote != null &&
            (shared != null || state == VectorSafetyState.CONTAMINATED) && last.save(remote))
        if (!state.requiresReboot && (!persisted || !published)) return Result(VectorSafetyState.UNKNOWN)
        return Result(state, last.report)
    }

    internal fun resolve(
        saved: List<Record>,
        stamp: String?,
        before: ServerGeneration?,
        server: ServerGeneration?,
        fresh: VectorReport?,
    ): Record {
        val boot = fresh?.daemon?.boot
        val previous = saved.mapNotNull { it.report }.firstOrNull {
            it.state == VectorSafetyState.CONTAMINATED && (boot == null || it.daemon.boot == boot)
        }
        val report = VectorSafetyGate.merge(previous, fresh)?.takeIf {
            it.state == VectorSafetyState.CONTAMINATED || it.server == server
        }
        // 片方だけ保存できていた場合も、世代の変化を示す記録を優先する。
        val prior = saved.mapNotNull { it.baseline }.filter { it.matches(stamp, boot) }
        val baseline = prior.firstOrNull { it.server != server } ?: prior.firstOrNull()
        // 旧版の FD 記録はカーネルの一致を確認できた場合に限り初回値に使う。
        val legacy = saved.firstNotNullOfOrNull { record ->
            record.report?.takeIf { record.baseline == null && it.daemon.boot == boot && it.server.normalStart }?.server
        }
        val first = baseline?.server ?: legacy ?: before ?: fresh?.server ?: server
        return Record(report, first?.takeIf { it.normalStart }?.let {
            VectorBaseline(it, stamp ?: baseline?.stamp, boot ?: baseline?.boot)
        })
    }

    private const val ROOT_MARKER = "FJHOME_ROOT"
    private fun probe(context: Context): Probe {
        val script = context.assets.open("vector-fd-check.sh").bufferedReader().use { it.readText() }
        // su の拒否と、root 取得後の検査失敗を区別する。導入ツール用の出力形式は変えない。
        val command = """[ "$(id -u)" = 0 ] || exit 1
            |echo $ROOT_MARKER
            |$script""".trimMargin()
        val output = try {
            runCommand("su", "-c", command)
        } catch (_: IOException) {
            return Probe(rootUnavailable = true)
        }
        return parseProbe(output)
    }

    internal fun parseProbe(output: Output?): Probe {
        output ?: return Probe()
        val lines = output.text.lines()
        val marker = lines.indexOf(ROOT_MARKER)
        if (marker < 0) return Probe(rootUnavailable = output.exit != 0)
        if (output.exit != 0 || marker + 1 != lines.lastIndex) return Probe()
        return Probe(VectorReport.parse(lines.last()))
    }

    private fun readProperty(name: String): Long? = ServerGeneration.property(name) ?: runCatching {
        runCommand("/system/bin/getprop", name)?.takeIf { it.exit == 0 }?.text?.toLongOrNull()
    }.getOrNull()

    internal data class Output(val exit: Int, val text: String)

    internal fun runCommand(vararg command: String): Output? {
        val process = ProcessBuilder(*command).redirectError(File("/dev/null")).start()
        // 終了を待つ前に読み取りを開始する。上限を超えた出力も EOF まで捨ててパイプを空ける。
        val reader = FutureTask {
            process.inputStream.bufferedReader().use { input ->
                val buffer = CharArray(4096)
                val received = StringBuilder()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (received.length <= buffer.size) received.append(buffer, 0, n)
                }
                received.takeIf { it.length <= buffer.size }?.toString()?.trim()
            }
        }
        try {
            Thread(reader, "FjHomeTweaks-Probe").apply { isDaemon = true }.start()
            process.outputStream.close()
            if (!process.waitFor(20, TimeUnit.SECONDS)) return null
            return Output(process.exitValue(), reader.get(1, TimeUnit.SECONDS) ?: return null)
        } finally {
            process.destroyForcibly()
            reader.cancel(true)
            process.inputStream.close()
        }
    }
}
