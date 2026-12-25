package net.ryuya_dev.fjhometweaks.guard

import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.UUID
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/**
 * 起動時の連続失敗を検知してフックを自動停止するバージョン認識型クラッシュガード。
 *
 * モジュールバージョン・OS ビルド・対象 FjHome APK のいずれかが更新されるか、
 * 設定画面から手動リセット（`resetEpoch` 更新）が行われると自動的に解除される。
 * 状態ファイルは DE ストレージ専用ディレクトリへ FileLock + 一時ファイル + `fd.sync()` +
 * 原子リネームで永続化し、クラッシュ直前でも破損を防ぐ。
 */
object CrashGuard {
    /** 状態ファイルおよび DexKit キャッシュを格納する DE ストレージ専用サブディレクトリ名 */
    const val GUARD_DIR_NAME = "fjhometweaks_guard"

    /** 連続失敗による自動セーフモード発動までの許容ストライク数 */
    const val MAX_STRIKES = CrashGuardPolicy.DEFAULT_MAX_STRIKES

    /** 保存されたクラッシュガード状態。 */
    data class State(
        val moduleVersion: Int = 0,
        val hostSignature: String = "",
        val strikes: Int = 0,
        val disabled: Boolean = false,
        val resetEpoch: Long = 0L,
        val attemptId: String = "",
        val pid: Int = 0,
        val startedAt: Long = 0L,
        val pendingStrike: Boolean = false,
    )

    data class PreviousExit(
        val pid: Int,
        val timestamp: Long,
        val reason: Int,
        val sdk: Int = Build.VERSION.SDK_INT,
    ) {
        val lowMemory get() = reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
            (sdk >= 37 && reason == ApplicationExitInfo.REASON_MEMORY_LIMITER)
    }

    /** [beginAttempt] の評価結果。 */
    data class BeginResult(
        val allowed: Boolean,
        val state: State,
        val temporaryPause: Boolean = false,
        val failureReason: String? = null,
    )

    /**
     * 起動試行時の状態遷移を評価する。
     * バージョン・ホスト署名・リセットエポックのいずれかが変化していれば状態を初期化する。
     */
    fun evaluateBegin(
        current: State,
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
        pid: Int = 0,
        previousExit: PreviousExit? = null,
        reloading: Boolean = false,
        priorAttemptId: String? = null,
    ): BeginResult {
        val versionChanged =
            current.moduleVersion != moduleVersion || current.hostSignature != hostSignature
        val epochReset = resetEpoch > 0L && current.resetEpoch != resetEpoch
        val initial =
            if (versionChanged || epochReset) {
                val effectiveEpoch = if (resetEpoch > 0L) resetEpoch else current.resetEpoch
                evaluateHealthy(moduleVersion, hostSignature, effectiveEpoch)
            } else {
                current
            }

        val exit = previousExit?.takeIf {
            !reloading && initial.pid > 0 && it.pid == initial.pid &&
                initial.startedAt > 0 && it.timestamp >= initial.startedAt
        }
        // 強制停止では前回分だけを取り消し、今回は通常の新規試行として保護する。
        val lowMemoryExit = exit?.lowMemory == true
        val base = if (initial.pendingStrike &&
            (lowMemoryExit || exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED)
        ) {
            val strikes = (initial.strikes - 1).coerceAtLeast(0)
            initial.copy(strikes = strikes, disabled = strikes >= MAX_STRIKES, pendingStrike = false)
        } else initial
        val continuing = reloading && !priorAttemptId.isNullOrEmpty() && priorAttemptId == base.attemptId
        if (lowMemoryExit || reloading) {
            if (!continuing && (base.disabled || base.strikes >= MAX_STRIKES)) {
                return BeginResult(allowed = false, state = base.copy(disabled = true))
            }
            return BeginResult(
                allowed = true,
                state = base.copy(
                    attemptId = UUID.randomUUID().toString(),
                    pid = pid,
                    startedAt = System.currentTimeMillis(),
                    pendingStrike = continuing && base.pendingStrike,
                ),
                temporaryPause = lowMemoryExit,
            )
        }

        // 経過時間だけで連続失敗を解除しないよう、判定窓の起点を今回の試行時刻に合わせる。
        val nowMs = System.currentTimeMillis()
        val kitCurrent = CrashGuardState(
            moduleVersion = base.moduleVersion,
            scopeSignature = base.hostSignature,
            strikes = base.strikes,
            disabled = base.disabled,
            resetEpoch = base.resetEpoch,
            lastAttemptAtMs = nowMs,
            windowStartAtMs = nowMs,
        )
        val (allowed, nextKit) = CrashGuardPolicy.evaluateBegin(
            current = kitCurrent,
            moduleVersion = moduleVersion,
            scopeSignature = hostSignature,
            resetEpoch = resetEpoch,
            nowMs = nowMs,
            maxStrikes = MAX_STRIKES,
        )
        if (!allowed) return BeginResult(allowed = false, state = base.copy(disabled = true))
        return BeginResult(
            allowed = true,
            state = base.copy(
                moduleVersion = nextKit.moduleVersion,
                hostSignature = nextKit.scopeSignature,
                strikes = nextKit.strikes,
                disabled = nextKit.disabled,
                resetEpoch = nextKit.resetEpoch,
                attemptId = UUID.randomUUID().toString(),
                pid = pid,
                startedAt = nowMs,
                pendingStrike = true,
            ),
        )
    }

    /** 安定稼働確認後の正常状態を生成する。 */
    fun evaluateHealthy(
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
    ): State {
        val kit = CrashGuardPolicy.evaluateHealthy(moduleVersion, hostSignature, resetEpoch)
        return State(
            moduleVersion = kit.moduleVersion,
            hostSignature = kit.scopeSignature,
            strikes = kit.strikes,
            disabled = kit.disabled,
            resetEpoch = kit.resetEpoch,
        )
    }

    /** プロセス名をファイル名として安全な文字列へ正規化する。 */
    fun sanitizeProcessName(processName: String?): String {
        val cleaned =
            processName
                ?.trim()
                ?.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                ?.take(96)
        return if (cleaned.isNullOrBlank()) "main" else cleaned
    }

    /** アンロック前にも呼び出すため、DE ストレージがなければ保留する。 */
    fun resolveDeviceProtectedFilesDir(
        context: Context? = null,
        deviceProtectedDataDir: String? = null,
    ): File? {
        if (context != null) {
            val fromContext =
                runCatching { context.createDeviceProtectedStorageContext().filesDir }.getOrNull()
            if (fromContext != null) return fromContext
        }
        val deDir = deviceProtectedDataDir?.takeIf { it.isNotBlank() }
        if (deDir != null) return File(deDir, "files")
        return null
    }

    /** アプリホスト用のクラッシュガード状態ファイルをプロセス別に生成する。 */
    fun appFile(
        context: Context? = null,
        deviceProtectedDataDir: String? = null,
        processName: String? = null,
    ): File? {
        val baseFilesDir =
            resolveDeviceProtectedFilesDir(context, deviceProtectedDataDir) ?: return null
        val guardDir = File(baseFilesDir, GUARD_DIR_NAME)
        val sanitizedProcess = sanitizeProcessName(processName)
        return File(guardDir, "crash_guard_$sanitizedProcess.properties")
    }

    /** 対象 APK・OS ビルド・SDK・split APK を網羅するホスト識別署名を生成する。 */
    fun hostSignatureForApk(
        apkPath: String?,
        hostVersionCode: Long = 0L,
        splitSourceDirs: Array<String>? = null,
    ): String {
        val fingerprint = runCatching { Build.FINGERPRINT }.getOrNull().orEmpty()
        val sdkInt = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
        val apkFile = apkPath?.let(::File)?.takeIf { it.isFile }
        val basePart =
            if (apkFile != null) {
                "${apkFile.path}|${apkFile.length()}|${apkFile.lastModified()}"
            } else {
                apkPath.orEmpty()
            }
        val splitPart =
            splitSourceDirs
                ?.filter { it.isNotBlank() }
                ?.sorted()
                ?.joinToString(",") { path ->
                    val split = File(path)
                    if (split.isFile) "$path:${split.length()}:${split.lastModified()}" else path
                }
                .orEmpty()
        return "$fingerprint|$sdkInt|$hostVersionCode|$basePart|$splitPart"
    }

    /**
     * 起動試行を記録し、フック実行を許可するかどうかを返す。
     * ファイルロックによりマルチプロセス・マルチスレッド競合を防ぐ。
     */
    @Synchronized
    fun beginAttempt(
        file: File?,
        hostSignature: String,
        moduleVersion: Int,
        resetEpoch: Long = 0L,
        pid: Int = 0,
        previousExit: PreviousExit? = null,
        reloading: Boolean = false,
        priorAttemptId: String? = null,
    ): BeginResult {
        fun begin(current: State) = evaluateBegin(
            current, moduleVersion, hostSignature, resetEpoch, pid, previousExit, reloading, priorAttemptId,
        )
        fun unavailable(reason: String, state: State = State(resetEpoch = resetEpoch)) =
            BeginResult(allowed = false, state = state, failureReason = reason)
        if (file == null) return unavailable("保護記録用の DE 領域を取得できません")
        return withFileLock(file) {
            val current = readState(file)
            val result = begin(current)
            if (result.state != current && !writeState(file, result.state)) {
                return@withFileLock unavailable("保護記録を書き込めません", current)
            }
            if (!result.allowed) {
                logWarn(
                    "CRASH_GUARD_BLOCKED file=${file.name} module=$moduleVersion strikes=${current.strikes}",
                )
            }
            result
        } ?: unavailable("保護記録のロックを取得できません")
    }

    /** 起動後の安定稼働を確認した段階でストライク数を 0 へリセットする。 */
    @Synchronized
    fun markHealthy(file: File?, attemptId: String): Boolean {
        if (file == null || attemptId.isEmpty()) return false
        return withFileLock(file) {
            val current = readState(file)
            if (current.attemptId != attemptId) return@withFileLock false
            val healthy =
                CrashGuardPolicy.evaluateHealthy(current.moduleVersion, current.hostSignature, current.resetEpoch)
            writeState(
                file,
                current.copy(
                    strikes = healthy.strikes,
                    disabled = healthy.disabled,
                    attemptId = "",
                    pendingStrike = false,
                ),
            )
        } ?: false
    }

    /** 保存されている状態ファイルを読み取る。 */
    fun readState(file: File?): State {
        if (file == null || !file.isFile) return State()
        return runCatching {
                val props = Properties()
                FileInputStream(file).use { props.load(it) }
                State(
                    attemptId = props.getProperty("attemptId", ""),
                    pid = props.getProperty("pid")?.toIntOrNull() ?: 0,
                    startedAt = props.getProperty("startedAt")?.toLongOrNull() ?: 0L,
                    pendingStrike = props.getProperty("pendingStrike", "false").toBoolean(),
                    moduleVersion = props.getProperty("moduleVersion", "0").toIntOrNull() ?: 0,
                    hostSignature = props.getProperty("hostSignature", ""),
                    strikes = props.getProperty("strikes", "0").toIntOrNull() ?: 0,
                    disabled = props.getProperty("disabled", "false").toBoolean(),
                    resetEpoch = props.getProperty("resetEpoch", "0").toLongOrNull() ?: 0L,
                )
            }
            .onFailure { error -> logWarn("CRASH_GUARD_READ_FAILED file=${file.absolutePath}", error) }
            .getOrDefault(State())
    }

    /** 一時ファイルへの書込・`fd.sync()`・原子リネームでクラッシュ耐性を確保して保存する。 */
    fun writeState(file: File, state: State): Boolean =
        runCatching {
                val parent = file.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    logWarn("CRASH_GUARD_MKDIR_FAILED dir=${parent.absolutePath}")
                    return@runCatching false
                }
                val props =
                    Properties().apply {
                        setProperty("attemptId", state.attemptId)
                        setProperty("pid", state.pid.toString())
                        setProperty("startedAt", state.startedAt.toString())
                        setProperty("pendingStrike", state.pendingStrike.toString())
                        setProperty("moduleVersion", state.moduleVersion.toString())
                        setProperty("hostSignature", state.hostSignature)
                        setProperty("strikes", state.strikes.toString())
                        setProperty("disabled", state.disabled.toString())
                        setProperty("resetEpoch", state.resetEpoch.toString())
                    }
                file.writeAtomically { props.store(it, "FjHomeTweaks CrashGuard") }.also {
                    if (!it) logWarn("CRASH_GUARD_RENAME_FAILED to=${file.absolutePath}")
                }
            }
            .onFailure { error -> logWarn("CRASH_GUARD_WRITE_FAILED file=${file.absolutePath}", error) }
            .getOrDefault(false)

    private inline fun <T> withFileLock(file: File, block: () -> T): T? {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            runCatching { parent.mkdirs() }
        }
        val lockFile = File(parent, "${file.name}.lock")
        val lockStream =
            runCatching { FileOutputStream(lockFile) }
                .onFailure { error ->
                    logWarn("CRASH_GUARD_LOCK_OPEN_FAILED file=${lockFile.absolutePath}", error)
                }
                .getOrNull() ?: return null

        return lockStream.use { stream ->
            val lock =
                runCatching { stream.channel.tryLock() }
                    .onFailure { error ->
                        logWarn("CRASH_GUARD_LOCK_FAILED file=${lockFile.absolutePath}", error)
                    }
                    .getOrNull() ?: return null
            try {
                block()
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    private fun logWarn(message: String, error: Throwable? = null) {
        runCatching {
            if (error != null) {
                Log.w(TweaksConfig.LOG_TAG, message, error)
            } else {
                Log.w(TweaksConfig.LOG_TAG, message)
            }
        }
    }
}

/** 同じディレクトリ内で同期書込し、書込・置換のどちらに失敗しても一時ファイルを片付ける。 */
internal inline fun File.writeAtomically(write: (FileOutputStream) -> Unit): Boolean {
    val tempFile = File.createTempFile(".$name.", ".tmp", absoluteFile.parentFile)
    var replaced = false
    try {
        FileOutputStream(tempFile).use { stream ->
            write(stream)
            stream.flush()
            stream.fd.sync()
        }
        replaced = tempFile.renameTo(this)
        return replaced
    } finally {
        if (!replaced) tempFile.delete()
    }
}
