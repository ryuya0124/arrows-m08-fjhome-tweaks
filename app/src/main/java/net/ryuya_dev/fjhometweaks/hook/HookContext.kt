package net.ryuya_dev.fjhometweaks.hook

import android.content.SharedPreferences
import android.util.Log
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
    private val remotePrefs: SharedPreferences?,
    val health: RuntimeHealthGuard,
) {
    @Volatile private var restore = TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION
    @Volatile private var parallel = TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION
    @Volatile private var wallpaper = TweaksConfig.DEFAULT_MPW_RESIZE_FIX
    @Volatile var animationParams = AnimationParams.DEFAULT
        private set
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

    init {
        runCatching { remotePrefs?.registerOnSharedPreferenceChangeListener(listener) }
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

    fun close() {
        runCatching { remotePrefs?.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /** 全フックで引数の取得や設定の参照より先に停止状態を確認する。 */
    fun intercept(method: Method, hooker: XposedInterface.Hooker): XposedInterface.HookHandle =
        xposed.hook(method).intercept { chain ->
            if (health.bypass) chain.proceed() else hooker.intercept(chain)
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
