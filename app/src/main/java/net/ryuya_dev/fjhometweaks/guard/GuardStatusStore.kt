package net.ryuya_dev.fjhometweaks.guard

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * FjHome プロセスから報告されたクラッシュガード状態および DexKit 解決ソースを
 * DE ストレージへ永続化し、設定 UI から参照できるようにするストア。
 */
object GuardStatusStore {
    internal const val SOURCE_UNAVAILABLE = "guard_unavailable"
    private const val PREFS_NAME = "crash_guard_status"

    private const val KEY_HAS_REPORT = "has_report"
    private const val KEY_BLOCKED = "blocked"
    private const val KEY_STRIKES = "strikes"
    private const val KEY_MODULE_VERSION = "module_version"
    private const val KEY_RESET_EPOCH = "reset_epoch"
    private const val KEY_UPDATED_AT = "updated_at"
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

    private val empty = Snapshot(false, false, 0, 0, 0L, 0L, "")
    @Volatile private var latest: Snapshot? = null
    private val loading = AtomicBoolean()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** 画面からはディスクや保存中のロックに触れない。 */
    fun readSnapshot(): Snapshot = latest ?: empty

    fun observe(context: Context, listener: () -> Unit) {
        listeners.add(listener)
        listener()
        if (latest != null || !loading.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            try {
                synchronized(this) {
                    if (latest == null) runCatching { publish(app, load(preferences(app))) }
                }
            } finally {
                loading.set(false)
            }
        }, "FjHomeTweaks-GuardLoad").start()
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun publish(context: Context, snapshot: Snapshot) {
        latest = snapshot
        context.mainExecutor.execute { listeners.forEach { it() } }
    }

    private fun preferences(context: Context): SharedPreferences =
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
        return runCatching {
            val prefs = preferences(context)
            // commit が失敗してもメモリ上は書き換わるため、保存前の確定値を先に確保する。
            if (latest == null) latest = load(prefs)
            val next = Snapshot(true, blocked, strikes.coerceIn(0, 100), moduleVersion,
                resetEpoch.coerceAtLeast(0L), System.currentTimeMillis(), resolverSource.orEmpty())
            val saved = prefs.edit()
                .putBoolean(KEY_HAS_REPORT, true)
                .putBoolean(KEY_BLOCKED, blocked)
                .putInt(KEY_STRIKES, next.strikes)
                .putInt(KEY_MODULE_VERSION, moduleVersion)
                .putLong(KEY_RESET_EPOCH, next.resetEpoch)
                .putLong(KEY_UPDATED_AT, next.updatedAt)
                .putString(KEY_RESOLVER_SOURCE, next.resolverSource)
                .commit()
            if (saved) publish(context, next)
            saved
        }.getOrDefault(false)
    }

    private fun load(prefs: SharedPreferences): Snapshot {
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
    fun clearAll(context: Context): Boolean = runCatching {
        val prefs = preferences(context)
        if (latest == null) latest = load(prefs)
        prefs.edit().clear().commit().also { if (it) publish(context, empty) }
    }.getOrDefault(false)
}
