package net.ryuya_dev.fjhometweaks.guard

import android.annotation.SuppressLint

internal enum class VectorSafetyState {
    HEALTHY, ROOT_UNAVAILABLE, RESTARTED, CONTAMINATED, UNKNOWN;

    val allowsOperations get() = this == HEALTHY || this == ROOT_UNAVAILABLE
    val requiresReboot get() = this == RESTARTED || this == CONTAMINATED
}

internal data class ServerGeneration(val count: Long, val elapsed: Long) {
    // M08 の通常起動でも system_server は 2 回起動することがある。
    val normalStart get() = count in 0L..2L && elapsed in 0L until 300_000L

    companion object {
        // ホストでは共有メモリ上のシステムプロパティだけを参照する。
        @get:SuppressLint("PrivateApi")
        private val getter by lazy {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }

        fun property(name: String): Long? = runCatching {
            (getter.invoke(null, name) as String).toLongOrNull()
        }.getOrNull()

        fun current(read: (String) -> Long? = ::property): ServerGeneration? {
            val count = read("sys.system_server.start_count") ?: return null
            val elapsed = read("sys.system_server.start_elapsed") ?: return null
            return ServerGeneration(count, elapsed).takeIf { count >= 0 && elapsed >= 0 }
        }
    }
}

internal data class VectorDaemon(val boot: String, val pid: Int, val ticks: Long)

internal data class VectorReport(
    val state: VectorSafetyState,
    val daemon: VectorDaemon,
    val server: ServerGeneration,
    val descriptor: String,
) {
    fun encode() = "${state.name} ${daemon.boot} ${daemon.pid} ${daemon.ticks} " +
        "${server.count} ${server.elapsed} $descriptor"

    companion object {
        private val format = Regex(
            "(HEALTHY|CONTAMINATED) ([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}) " +
                "([1-9][0-9]*) ([1-9][0-9]*) ([0-9]+) ([0-9]+) ([0-9]+:[0-9]+)",
        )

        fun parse(raw: String?): VectorReport? = runCatching {
            val values = format.matchEntire(raw ?: return null)?.groupValues ?: return null
            VectorReport(
                VectorSafetyState.valueOf(values[1]),
                VectorDaemon(values[2], values[3].toInt(), values[4].toLong()),
                ServerGeneration(values[5].toLong(), values[6].toLong()),
                values[7],
            )
        }.getOrNull()
    }
}

/** FD 検査の成否とは独立に、同じカーネルで最初に観測した正常な世代を保持する。 */
internal data class VectorBaseline(val server: ServerGeneration, val stamp: String?, val boot: String?) {
    fun encode() = "${server.count} ${server.elapsed} ${stamp ?: "-"} ${boot ?: "-"}"

    fun matches(currentStamp: String?, currentBoot: String?): Boolean {
        if (boot != null && currentBoot != null) return boot == currentBoot
        if (stamp == null || currentStamp == null) return true
        return stamp.substringBefore(':') != currentStamp.substringBefore(':') || stamp == currentStamp
    }

    companion object {
        // framework 再起動で変わり得る BOOT_COUNT を解除の根拠にしない。
        fun bootStamp(read: (String) -> Long? = ServerGeneration.Companion::property): String? {
            for (name in listOf("ro.boottime.init", "ro.runtime.firstboot")) {
                val value = read(name) ?: continue
                if (value > 0) return "$name:$value"
            }
            return null
        }

        fun parse(raw: String?): VectorBaseline? {
            val fields = raw?.split(' ') ?: return null
            if (fields.size != 4) return null
            val server = ServerGeneration(fields[0].toLongOrNull() ?: return null,
                fields[1].toLongOrNull() ?: return null)
            if (!server.normalStart) return null
            return VectorBaseline(server, fields[2].takeUnless { it == "-" }, fields[3].takeUnless { it == "-" })
        }
    }
}

/** 汚染はカーネル起動単位で固定し、正常判定は起動世代が完全に一致する間だけ使う。 */
internal object VectorSafetyGate {
    const val KEY = "vector_fd_report"
    const val BASELINE_KEY = "vector_server_baseline"

    fun merge(previous: VectorReport?, fresh: VectorReport?): VectorReport? {
        if (previous?.state == VectorSafetyState.CONTAMINATED &&
            (fresh == null || previous.daemon.boot == fresh.daemon.boot)
        ) return previous
        return fresh
    }

    fun state(
        server: ServerGeneration?,
        report: VectorReport?,
        previousServer: ServerGeneration? = null,
        daemon: VectorDaemon? = report?.daemon,
        rootUnavailable: Boolean = false,
    ): VectorSafetyState = when {
        report?.state == VectorSafetyState.CONTAMINATED &&
            (daemon == null || report.daemon.boot == daemon.boot) -> VectorSafetyState.CONTAMINATED
        server == null || server.count < 0 || server.elapsed < 0 -> VectorSafetyState.UNKNOWN
        !server.normalStart || (previousServer != null && server != previousServer) -> VectorSafetyState.RESTARTED
        report != null && report.daemon != daemon -> VectorSafetyState.UNKNOWN
        report != null && report.server != server -> VectorSafetyState.RESTARTED
        report?.state == VectorSafetyState.HEALTHY -> VectorSafetyState.HEALTHY
        rootUnavailable -> VectorSafetyState.ROOT_UNAVAILABLE
        else -> VectorSafetyState.UNKNOWN
    }

    fun allowHost(state: VectorSafetyState, server: ServerGeneration?): Boolean =
        server?.normalStart == true && (state.allowsOperations || state == VectorSafetyState.UNKNOWN)

    fun allowHotReload(state: VectorSafetyState, server: ServerGeneration?, tripped: Boolean) =
        !tripped && allowHost(state, server)

    fun allowRequest(state: VectorSafetyState, force: Boolean, attempted: Boolean) =
        state.allowsOperations && (force || !attempted)
}
