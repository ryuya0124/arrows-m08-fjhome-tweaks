package net.ryuya_dev.fjhometweaks.hook;

import android.content.SharedPreferences;
import android.util.Log;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * FjHome Tweaks の Vector（libxposed API 102）エントリーポイント。
 * 対象ランチャー（FjHome）のロード時に RemotePreferences を初期化し、
 * 登録された各 {@link FjHomeFeatureHook} を安全に組み込む。
 */
public final class FjHomeTweaksModule extends XposedModule {

    private static final AtomicBoolean HOOKS_INSTALLED = new AtomicBoolean(false);

    public FjHomeTweaksModule() {
        super();
    }

    /**
     * 有効化する拡張機能フックの一覧を構築する。
     * 新機能を追加する際はここへ {@link FjHomeFeatureHook} 実装を追加する。
     */
    private static List<FjHomeFeatureHook> createFeatureHooks() {
        return Collections.singletonList(new OpenAnimationFeatureHook());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TweaksConfig.TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        if (!HOOKS_INSTALLED.compareAndSet(false, true)) {
            return;
        }

        ClassLoader classLoader = param.getClassLoader();
        if (classLoader == null) {
            log(Log.WARN, TweaksConfig.LOG_TAG, "FjHome の ClassLoader を取得できなかったためフックを中止しました");
            HOOKS_INSTALLED.set(false);
            return;
        }

        SharedPreferences remotePrefs = loadRemotePreferencesSafely();
        HookContext context = new HookContext(this, classLoader, remotePrefs);

        List<FjHomeFeatureHook> featureHooks = createFeatureHooks();
        for (FjHomeFeatureHook featureHook : featureHooks) {
            try {
                featureHook.install(context);
            } catch (Throwable throwable) {
                context.logError(
                        "機能フック [" + featureHook.getFeatureId() + "] の初期化に失敗しました",
                        throwable
                );
            }
        }
    }

    /**
     * Vector の RemotePreferences を安全に取得する。
     * 取得に失敗した場合は null を返し、各機能が既定値で動作するようにする。
     */
    private SharedPreferences loadRemotePreferencesSafely() {
        try {
            return getRemotePreferences(TweaksConfig.PREFS_GROUP);
        } catch (Throwable throwable) {
            log(
                    Log.WARN,
                    TweaksConfig.LOG_TAG,
                    "RemotePreferences の取得に失敗したため既定値で動作します",
                    throwable
            );
            return null;
        }
    }
}
