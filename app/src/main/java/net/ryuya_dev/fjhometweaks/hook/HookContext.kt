package net.ryuya_dev.fjhometweaks.hook

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/**
 * 各 [FjHomeFeatureHook] へ渡す実行コンテキスト。
 * RemotePreferences の安全な参照とログ出力を集約する。
 */
class HookContext(
    val xposed: XposedInterface,
    val classLoader: ClassLoader,
    private val remotePrefs: SharedPreferences?,
) {
    /**
     * 指定キーの有効/無効設定を RemotePreferences から取得する。
     * RemotePreferences が利用できない場合や読み取り失敗時は既定値を返す。
     */
    fun isEnabled(key: String, defaultValue: Boolean): Boolean {
        val prefs = remotePrefs ?: return defaultValue
        return runCatching { prefs.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)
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
