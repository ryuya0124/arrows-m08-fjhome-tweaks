package net.ryuya_dev.fjhometweaks.hook;

import android.content.SharedPreferences;
import android.util.Log;

import io.github.libxposed.api.XposedInterface;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * 各 {@link FjHomeFeatureHook} へ渡す実行コンテキスト。
 * RemotePreferences の安全な参照とログ出力を集約する。
 */
public final class HookContext {

    private final XposedInterface xposed;
    private final ClassLoader classLoader;
    private final SharedPreferences remotePrefs;

    public HookContext(
            XposedInterface xposed,
            ClassLoader classLoader,
            SharedPreferences remotePrefs
    ) {
        this.xposed = xposed;
        this.classLoader = classLoader;
        this.remotePrefs = remotePrefs;
    }

    /** libxposed API インターフェースを返す。 */
    public XposedInterface getXposed() {
        return xposed;
    }

    /** 対象アプリの ClassLoader を返す。 */
    public ClassLoader getClassLoader() {
        return classLoader;
    }

    /**
     * 指定キーの有効/無効設定を RemotePreferences から取得する。
     * RemotePreferences が利用できない場合や読み取り失敗時は既定値を返す。
     */
    public boolean isEnabled(String key, boolean defaultValue) {
        if (remotePrefs == null) {
            return defaultValue;
        }
        try {
            return remotePrefs.getBoolean(key, defaultValue);
        } catch (Throwable throwable) {
            return defaultValue;
        }
    }

    /** 情報ログを出力する。 */
    public void logInfo(String message) {
        xposed.log(Log.INFO, TweaksConfig.LOG_TAG, message);
    }

    /** 警告ログを出力する。 */
    public void logWarn(String message, Throwable throwable) {
        if (throwable == null) {
            xposed.log(Log.WARN, TweaksConfig.LOG_TAG, message);
        } else {
            xposed.log(Log.WARN, TweaksConfig.LOG_TAG, message, throwable);
        }
    }

    /** エラーログを出力する。 */
    public void logError(String message, Throwable throwable) {
        if (throwable == null) {
            xposed.log(Log.ERROR, TweaksConfig.LOG_TAG, message);
        } else {
            xposed.log(Log.ERROR, TweaksConfig.LOG_TAG, message, throwable);
        }
    }
}
