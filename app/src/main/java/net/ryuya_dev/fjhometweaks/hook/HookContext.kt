package net.ryuya_dev.fjhometweaks.hook

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import net.ryuya_dev.fjhometweaks.config.AnimationParams
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard

/**
 * 各 [FjHomeFeatureHook] へ渡す実行コンテキスト。
 * RemotePreferences の安全な参照とログ出力を集約する。
 */
class HookContext(
    val xposed: XposedInterface,
    val classLoader: ClassLoader,
    remotePrefs: SharedPreferences?,
    val health: RuntimeHealthGuard,
    private val deoptSession: AutoDeoptSession? = null,
    private val hotReloadGate: HotReloadGate = HotReloadGate().apply { track() },
) {
    @Volatile private var remotePrefs: SharedPreferences? = remotePrefs
    private var closed = false
    private var deoptScheduled = false
    @Volatile private var restore = TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION
    @Volatile private var parallel = TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION
    @Volatile private var wallpaper = TweaksConfig.DEFAULT_MPW_RESIZE_FIX
    @Volatile var animationParams = AnimationParams.DEFAULT
        private set
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

    init {
        remotePrefs?.let(::observePreferences)
    }

    /** 初回アンロックまで取得できなかった設定を、稼働中の世代に一度だけ接続する。 */
    @Synchronized
    fun attachRemotePreferences(prefs: SharedPreferences) {
        if (closed || remotePrefs != null) return
        remotePrefs = prefs
        observePreferences(prefs)
    }

    private fun observePreferences(prefs: SharedPreferences) {
        runCatching { prefs.registerOnSharedPreferenceChangeListener(listener) }
        refresh()
    }

    private fun refresh() {
        val prefs = remotePrefs ?: return
        animationParams = AnimationParams.fromPreferences(prefs)
        runCatching {
            restore = prefs.getBoolean(TweaksConfig.KEY_RESTORE_OPEN_ANIMATION, TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION)
            parallel = prefs.getBoolean(TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION, TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION)
            wallpaper = prefs.getBoolean(TweaksConfig.KEY_MPW_RESIZE_FIX, TweaksConfig.DEFAULT_MPW_RESIZE_FIX)
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        deoptSession?.retire()
        runCatching { remotePrefs?.unregisterOnSharedPreferenceChangeListener(listener) }
        remotePrefs = null
    }

    /** 途中で例外や早期リターンがあれば、登録済みのフックを逆順で解除する。 */
    internal inline fun installHooks(parent: HookTransaction? = null, register: (HookTransaction) -> Unit) {
        val tx = HookTransaction { logWarn("フックの登録取り消しに失敗しました", it) }
        try {
            register(tx)
            tx.commit()
            // 任意機能が成功しても、親の必須フックが失敗したときはまとめて戻す。
            parent?.addCleanup { tx.releaseAll() }
        } finally {
            tx.rollback()
        }
    }

    internal fun intercept(
        tx: HookTransaction,
        method: Method,
        onBypass: ((XposedInterface.Chain) -> Unit)? = null,
        hooker: XposedInterface.Hooker,
    ) = tx.addHook(intercept(method, onBypass, hooker))

    /** 全フックで引数の取得や設定の参照より先に停止状態を確認する。 */
    fun intercept(
        method: Method,
        onBypass: ((XposedInterface.Chain) -> Unit)? = null,
        hooker: XposedInterface.Hooker,
    ): XposedInterface.HookHandle {
        val handle = xposed.hook(method).intercept { chain ->
            hotReloadGate.invoke(chain) {
                if (health.bypass) {
                    // 停止直前に取得済みの描画参照だけは解放し、元の呼び出しを必ず通す。
                    if (onBypass != null) runCatching { onBypass(chain) }
                    chain.proceed()
                } else hooker.intercept(chain)
            }
        }
        try {
            deoptSession?.let { session ->
                session.record(method)
                if (!health.bypass) {
                    // フレームワークではクラス全体に影響が及ばないよう、登録したメソッドだけを対象にする。
                    val owner = method.declaringClass
                    if (owner.name.startsWith("android.") || owner.name.startsWith("java.") ||
                        owner.name.startsWith("javax.")
                    ) {
                        session.deoptimizeSync(listOf(method))
                    } else {
                        session.deoptimizeClassesSync(owner)
                    }
                }
            }
        } catch (error: Throwable) {
            // 呼び出し元がハンドルを受け取る前の失敗はここで取り消す。
            runCatching { handle.unhook() }
            throw error
        }
        return handle
    }

    /** 登録済みのフックを呼び出す側の最適化を非同期で解除する。 */
    @Synchronized
    fun scheduleDeopt(context: Context) {
        if (closed || health.bypass || deoptScheduled) return
        deoptSession?.scheduleCallGraph(context)
        deoptScheduled = true
    }

    fun isEnabled(key: String, defaultValue: Boolean): Boolean =
        !health.bypass && when (key) {
            TweaksConfig.KEY_RESTORE_OPEN_ANIMATION -> restore
            TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION -> parallel
            TweaksConfig.KEY_MPW_RESIZE_FIX -> wallpaper
            else -> defaultValue
        }

    /** 情報ログを出力する。 */
    fun logInfo(message: String) {
        xposed.log(Log.INFO, TweaksConfig.LOG_TAG, message)
    }

    /** 警告ログを出力する。 */
    fun logWarn(message: String, throwable: Throwable? = null) {
        if (throwable == null) {
            xposed.log(Log.WARN, TweaksConfig.LOG_TAG, message)
        } else {
            xposed.log(Log.WARN, TweaksConfig.LOG_TAG, message, throwable)
        }
    }

    /** エラーログを出力する。 */
    fun logError(message: String, throwable: Throwable? = null) {
        if (throwable == null) {
            xposed.log(Log.ERROR, TweaksConfig.LOG_TAG, message)
        } else {
            xposed.log(Log.ERROR, TweaksConfig.LOG_TAG, message, throwable)
        }
    }
}
