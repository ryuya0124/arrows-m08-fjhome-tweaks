package net.ryuya_dev.fjhometweaks.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import java.io.File
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import net.ryuya_dev.fjhometweaks.guard.ServerGeneration
import net.ryuya_dev.fjhometweaks.guard.VectorBaseline
import net.ryuya_dev.fjhometweaks.guard.VectorReport
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyGate
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState

/** 管理画面の直列ワーカー専用。保存済みの正常判定だけで操作を許可しない。 */
internal object VectorDiagnostics {
    private const val CONTAMINATION_STAMP = "vector_contamination_stamp"
    private var last = Record()
    private val localWrites = Persistence()
    private var localPreferences: SharedPreferences? = null

    data class Result(val state: VectorSafetyState, val report: VectorReport? = null)
    data class Probe(val report: VectorReport? = null, val rootUnavailable: Boolean = false)
    data class Record(
        val report: VectorReport? = null,
        val baseline: VectorBaseline? = null,
        // 初回検査がソフト再起動後だと正常な基準値がないため、汚染検知時の起動印を別に保持する。
        val contaminationStamp: String? = null,
    ) {
        fun contaminatedAt(stamp: String?): Boolean =
            report?.state == VectorSafetyState.CONTAMINATED && stamp != null &&
                (contaminationStamp ?: baseline?.takeIf { it.boot == report.daemon.boot }?.stamp) == stamp

        fun save(prefs: SharedPreferences): Boolean = runCatching {
            val editor = prefs.edit()
            if (report == null) editor.remove(VectorSafetyGate.KEY)
            else editor.putString(VectorSafetyGate.KEY, report.encode())
            if (baseline == null) editor.remove(VectorSafetyGate.BASELINE_KEY)
            else editor.putString(VectorSafetyGate.BASELINE_KEY, baseline.encode())
            if (contaminationStamp == null) editor.remove(CONTAMINATION_STAMP)
            else editor.putString(CONTAMINATION_STAMP, contaminationStamp)
            editor.commit()
        }.getOrDefault(false)
    }

    private fun read(prefs: SharedPreferences): Record {
        val report = VectorReport.parse(prefs.getString(VectorSafetyGate.KEY, null))
        val baseline = VectorBaseline.parse(prefs.getString(VectorSafetyGate.BASELINE_KEY, null))
        val stamp = if (report?.state == VectorSafetyState.CONTAMINATED)
            prefs.getString(CONTAMINATION_STAMP, null) else null
        return Record(report, baseline, stamp)
    }

    /** 軽量判定だけで確定できなければ null を返し、FD 検査に進む。 */
    internal fun quickResult(
        saved: List<Record>,
        stamp: String?,
        server: ServerGeneration?,
        deep: Boolean = false,
    ): Result? {
        if (deep) return null
        var needsProbe = server?.normalStart != true
        for (record in saved) {
            val baseline = record.baseline
            val report = record.report
            if (report?.state == VectorSafetyState.CONTAMINATED) {
                // 起動印が違う場合も、別のカーネルだと FD 検査で確認するまで解除しない。
                if (record.contaminatedAt(stamp)) {
                    return Result(VectorSafetyState.CONTAMINATED, report)
                }
                needsProbe = true
            }
            if (baseline != null && baseline.matches(stamp, null) && baseline.server != server) {
                needsProbe = true
            }
        }
        return if (needsProbe) null else Result(VectorSafetyState.HEALTHY)
    }

    /** ローカルと接続世代ごとに分け、失敗で更新されたメモリ値を永続化の証拠にしない。 */
    internal class Persistence {
        private var confirmed: VectorBaseline? = null
        var unconfirmedReport = false
            private set

        fun saveBaseline(prefs: SharedPreferences, saved: Record, baseline: VectorBaseline): Boolean {
            if (unconfirmedReport) return false
            if (baseline == confirmed && baseline == saved.baseline) return true
            val committed = runCatching {
                prefs.edit().putString(VectorSafetyGate.BASELINE_KEY, baseline.encode()).commit()
            }.getOrDefault(false)
            confirmed = baseline.takeIf { committed }
            return committed
        }

        fun save(prefs: SharedPreferences, record: Record): Boolean {
            val committed = record.save(prefs)
            confirmed = record.baseline.takeIf { committed }
            unconfirmedReport = !committed
            return committed
        }

        fun needsReport(saved: Record?, stamp: String?): Boolean =
            unconfirmedReport || saved?.contaminatedAt(stamp) != true
    }

    fun inspect(
        context: Context,
        remote: SharedPreferences?,
        remoteWrites: Persistence?,
        deep: Boolean = false,
    ): Result {
        check(Looper.myLooper() != Looper.getMainLooper())
        val stamp = VectorBaseline.bootStamp()
        val before = ServerGeneration.current()
        val local = localPreferences ?: context.applicationContext.createDeviceProtectedStorageContext()
            .getSharedPreferences("vector_safety", Context.MODE_PRIVATE)
            .also { localPreferences = it }
        val shared = runCatching { remote?.let(::read) }.getOrNull()
        val stored = read(local)
        val saved = listOfNotNull(last, stored, shared)
        // レポート全体が未確定なら、古い正常値を再配信せず固定スクリプトで再検査する。
        val quick = quickResult(saved, stamp, before, deep)?.takeUnless {
            it.state == VectorSafetyState.HEALTHY && (localWrites.unconfirmedReport ||
                remoteWrites?.unconfirmedReport == true)
        }
        if (quick != null) {
            if (quick.state == VectorSafetyState.CONTAMINATED) {
                // サービス未接続時に検知した汚染も、接続後にホストへ知らせる。
                last = saved.first { it.contaminatedAt(stamp) }
                if (localWrites.needsReport(stored, stamp)) localWrites.save(local, last)
                if (remote != null && remoteWrites?.needsReport(shared, stamp) == true) {
                    remoteWrites.save(remote, last)
                }
                return quick
            }
            // 軽量判定では FD 記録に触れず、未保存の基準値だけを補う。
            val baseline = saved.firstNotNullOfOrNull { record ->
                record.baseline?.takeIf { it.matches(stamp, null) }
            } ?: VectorBaseline(checkNotNull(before), stamp, null)
            last = Record(baseline = baseline)
            val persisted = localWrites.saveBaseline(local, stored, baseline)
            val published = remoteWrites == null || (remote != null && shared != null &&
                remoteWrites.saveBaseline(remote, shared, baseline))
            return if (persisted && published) quick else Result(VectorSafetyState.UNKNOWN)
        }

        // 同じ結果でも再検査の完了をホストへ配信し、途中終了時の正常判定の再利用も防ぐ。
        if (shared?.report?.state == VectorSafetyState.HEALTHY) {
            runCatching { remote?.edit()?.remove(VectorSafetyGate.KEY)?.commit() }
        }
        val probe = runCatching { probe(context) }.getOrDefault(Probe())
        val server = ServerGeneration.current() ?: probe.report?.server
        last = resolve(saved, stamp, before, server, probe.report)
        val state = VectorSafetyGate.state(server, last.report, last.baseline?.server,
            rootUnavailable = probe.rootUnavailable)
        val persisted = localWrites.save(local, last)
        // 読み出せなかった共有記録を正常判定で上書きしない。
        val published = remoteWrites == null || (remote != null &&
            (shared != null || state == VectorSafetyState.CONTAMINATED) && remoteWrites.save(remote, last))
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
        val previous = saved.firstOrNull {
            it.report?.state == VectorSafetyState.CONTAMINATED && (boot == null || it.report.daemon.boot == boot)
        }
        val report = VectorSafetyGate.merge(previous?.report, fresh)?.takeIf {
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
        val resolvedBaseline = first?.takeIf { it.normalStart }?.let {
            VectorBaseline(it, stamp ?: baseline?.stamp, boot ?: baseline?.boot)
        }
        // 検査不能時に前回の汚染を今回の起動に結び付けない。
        val contaminationStamp = when {
            report?.state != VectorSafetyState.CONTAMINATED -> null
            fresh == null -> previous?.contaminationStamp
            else -> stamp
        }
        return Record(report, resolvedBaseline, contaminationStamp)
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
