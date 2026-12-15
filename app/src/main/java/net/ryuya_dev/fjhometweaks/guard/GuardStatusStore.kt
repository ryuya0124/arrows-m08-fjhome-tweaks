package net.ryuya_dev.fjhometweaks.guard

import android.content.Context
import android.content.SharedPreferences

/**
 * FjHome プロセスから報告されたクラッシュガード状態および DexKit 解決ソースを
 * DE ストレージへ永続化し、設定 UI から参照できるようにするストア。
 */
object GuardStatusStore {
    private const val PREFS_NAME = "crash_guard_status"

    private const val KEY_HAS_REPORT = "has_report"
    private const val KEY_BLOCKED = "blocked"
    private const val KEY_STRIKES = "strikes"
    private const val KEY_MODULE_VERSION = "module_version"
    private const val KEY_RESET_EPOCH = "reset_epoch"
    internal const val KEY_UPDATED_AT = "updated_at"
    private const val KEY_RESOLVER_SOURCE = "resolver_source"

    /** UI 表示用のクラッシュガード状態スナップショット。 */
    data class Snapshot(
        val hasReport: Boolean,
        val blocked: Boolean,
        val strikes: Int,
        val moduleVersion: Int,
        val resetEpoch: Long,
        val updatedAt: Long,
        val resolverSource: String,
    ) {
        /** 現在のモジュールバージョンと手動リセットエポックに照らしてブロック中か判定する。 */
        fun isActiveBlocked(currentModuleVersion: Int, currentResetEpoch: Long): Boolean {
            if (!hasReport || !blocked) return false
            if (moduleVersion != currentModuleVersion) return false
            return currentResetEpoch <= 0L || resetEpoch >= currentResetEpoch
        }
    }

    internal fun preferences(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** ホストプロセスから報告された状態を同期書込で永続化する。 */
    @Synchronized
    fun saveReport(
        context: Context,
        blocked: Boolean,
        strikes: Int,
        moduleVersion: Int,
        resetEpoch: Long,
        resolverSource: String?,
    ): Boolean {
        if (moduleVersion <= 0) return false
        return preferences(context)
            .edit()
            .putBoolean(KEY_HAS_REPORT, true)
            .putBoolean(KEY_BLOCKED, blocked)
            .putInt(KEY_STRIKES, strikes.coerceIn(0, 100))
            .putInt(KEY_MODULE_VERSION, moduleVersion)
            .putLong(KEY_RESET_EPOCH, resetEpoch.coerceAtLeast(0L))
            .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
            .putString(KEY_RESOLVER_SOURCE, resolverSource.orEmpty())
            .commit()
    }

    /** 現在の保存状態を読み取る。 */
    @Synchronized
    fun readSnapshot(context: Context): Snapshot {
        val prefs = preferences(context)
        return Snapshot(
            hasReport = prefs.getBoolean(KEY_HAS_REPORT, false),
            blocked = prefs.getBoolean(KEY_BLOCKED, false),
            strikes = prefs.getInt(KEY_STRIKES, 0),
            moduleVersion = prefs.getInt(KEY_MODULE_VERSION, 0),
            resetEpoch = prefs.getLong(KEY_RESET_EPOCH, 0L),
            updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L),
            resolverSource = prefs.getString(KEY_RESOLVER_SOURCE, "").orEmpty(),
        )
    }

    /** 手動リセット時に保存済みブロック状態をクリアする。 */
    @Synchronized
    fun clearAll(context: Context): Boolean = preferences(context).edit().clear().commit()
}
