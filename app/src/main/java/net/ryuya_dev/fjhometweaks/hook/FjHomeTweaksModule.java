package net.ryuya_dev.fjhometweaks.hook;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import net.ryuya_dev.fjhometweaks.BuildConfig;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;
import net.ryuya_dev.fjhometweaks.dex.DexFeatureCache;
import net.ryuya_dev.fjhometweaks.guard.CrashGuard;
import net.ryuya_dev.fjhometweaks.guard.GuardStatusProvider;

/**
 * FjHome Tweaks の Vector（libxposed API 102）エントリーポイント。
 *
 * <p>起動時に OneUIMods 型のバージョン認識型 {@link CrashGuard} を評価し、
 * 連続クラッシュ時は自動的にセーフモードへ移行してランチャーの無限クラッシュを防ぐ。
 * 正常時は {@link DexFeatureCache} からキャッシュヒット機能を 0ms で即時フックし、
 * キャッシュミス機能のみバックグラウンドスレッドで DexKit 解析してフック・永続化する。</p>
 */
public final class FjHomeTweaksModule extends XposedModule {

    /** 起動後この秒数クラッシュせずに稼働すれば健全とみなしストライク数をリセットする */
    private static final long HEALTHY_DELAY_SECONDS = 10L;

    private static final AtomicBoolean HOOKS_INITIALIZED = new AtomicBoolean(false);

    /** 遅延 markHealthy と状態報告を行うデーモンスケジューラ。 */
    private final ScheduledThreadPoolExecutor guardScheduler =
            createGuardScheduler();

    /** キャッシュミス時の DexKit 解析をメインスレッド外で直列実行するワーカー。 */
    private final ThreadPoolExecutor dexWorker =
            createDexWorker();

    private volatile String lastResolverSource = "";

    public FjHomeTweaksModule() {
        super();
    }

    private static ScheduledThreadPoolExecutor createGuardScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "FjHomeTweaks-Guard");
            thread.setDaemon(true);
            return thread;
        });
        executor.setKeepAliveTime(30, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static ThreadPoolExecutor createDexWorker() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1,
                1,
                20,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "FjHomeTweaks-Dex");
                    thread.setDaemon(true);
                    return thread;
                }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * 有効化する拡張機能フックの一覧を構築する。
     * 新機能を追加する際はここへ {@link FjHomeFeatureHook} 実装を追加する。
     */
    private static List<FjHomeFeatureHook> createFeatureHooks() {
        return Collections.singletonList(new OpenAnimationFeatureHook());
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            DexFeatureCache.configureModule(getModuleApplicationInfo());
        } catch (Throwable throwable) {
            log(Log.WARN, TweaksConfig.LOG_TAG, "モジュール ApplicationInfo の登録に失敗しました", throwable);
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TweaksConfig.TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        if (!HOOKS_INITIALIZED.compareAndSet(false, true)) {
            return;
        }

        ClassLoader classLoader = param.getClassLoader();
        if (classLoader == null) {
            log(Log.WARN, TweaksConfig.LOG_TAG, "FjHome の ClassLoader を取得できなかったためフックを中止しました");
            HOOKS_INITIALIZED.set(false);
            return;
        }

        ApplicationInfo appInfo = param.getApplicationInfo();
        String processName = resolveProcessName(param.getPackageName());
        SharedPreferences remotePrefs = loadRemotePreferencesSafely();
        long resetEpoch = readResetEpoch(remotePrefs);

        String hostSignature = CrashGuard.hostSignatureForApk(
                appInfo != null ? appInfo.sourceDir : null,
                0L,
                appInfo != null ? appInfo.splitSourceDirs : null
        );
        File guardFile = CrashGuard.appFile(
                null,
                appInfo != null ? appInfo.deviceProtectedDataDir : null,
                appInfo != null ? appInfo.dataDir : null,
                processName
        );

        // クラッシュガード起動試行チェック（連続 3 回失敗時はセーフモードで自動スキップ）
        CrashGuard.BeginResult begin = CrashGuard.beginAttempt(
                guardFile,
                hostSignature,
                BuildConfig.VERSION_CODE,
                resetEpoch
        );
        if (!begin.allowed) {
            log(
                    Log.WARN,
                    TweaksConfig.LOG_TAG,
                    "クラッシュ保護（セーフモード）発動中のためフックをスキップします (strikes="
                            + begin.state.strikes + ")"
            );
            scheduleGuardReport(true, begin.state.strikes, begin.state.resetEpoch, "safe_mode", 1500L);
            return;
        }

        HookContext context = new HookContext(this, classLoader, remotePrefs);
        DexFeatureCache.TargetInfo targetInfo = new DexFeatureCache.TargetInfo(
                appInfo != null ? appInfo.sourceDir : null,
                appInfo != null ? appInfo.deviceProtectedDataDir : null,
                appInfo != null ? appInfo.dataDir : null,
                processName,
                0L,
                appInfo != null ? appInfo.splitSourceDirs : null
        );

        List<FjHomeFeatureHook> featureHooks = createFeatureHooks();
        List<FjHomeFeatureHook> cacheMissedHooks = new ArrayList<>();

        // 1. キャッシュヒット分はメインスレッドをブロックせず即時フック適用
        for (FjHomeFeatureHook featureHook : featureHooks) {
            DexFeatureCache.CachedEntry cached =
                    DexFeatureCache.readCachedFeature(featureHook.getFeatureId(), targetInfo);
            if (cached != null) {
                installFeatureSafely(
                        featureHook,
                        context,
                        cached.ready ? cached.bindings : Collections.emptyMap(),
                        cached.ready ? "dexkit_cache" : "reflection_fallback"
                );
            } else {
                cacheMissedHooks.add(featureHook);
            }
        }

        // 2. キャッシュミス分はバックグラウンドワーカーで 1 パスまとめて DexKit 解析 → フック適用
        if (!cacheMissedHooks.isEmpty()) {
            dexWorker.execute(() -> runDexBatchAndInstall(cacheMissedHooks, targetInfo, context));
        }

        // 3. 一定時間の安定稼働後にストライク数をリセットし、UI へ健全状態を報告
        guardScheduler.schedule(() -> {
            CrashGuard.markHealthy(
                    guardFile,
                    hostSignature,
                    BuildConfig.VERSION_CODE,
                    resetEpoch
            );
            reportGuardStatusToApp(false, 0, resetEpoch, lastResolverSource);
        }, HEALTHY_DELAY_SECONDS, TimeUnit.SECONDS);

        // 起動直後にも現在状態を軽く報告して UI の即時確認を補助
        scheduleGuardReport(false, begin.state.strikes, begin.state.resetEpoch, lastResolverSource, 2000L);
    }

    /** キャッシュミス機能群を 1 つの DexKitBridge でまとめて解析しフックを適用する。 */
    private void runDexBatchAndInstall(
            List<FjHomeFeatureHook> missedHooks,
            DexFeatureCache.TargetInfo targetInfo,
            HookContext context
    ) {
        Map<String, DexFeatureCache.FeatureScanner> scanners = new LinkedHashMap<>();
        for (FjHomeFeatureHook hook : missedHooks) {
            scanners.put(hook.getFeatureId(), hook::scanDexBindings);
        }

        Map<String, Map<String, String>> resolvedMap =
                DexFeatureCache.resolveFeaturesBatch(scanners, targetInfo);

        for (FjHomeFeatureHook hook : missedHooks) {
            Map<String, String> bindings = resolvedMap.get(hook.getFeatureId());
            boolean hasBindings = bindings != null && !bindings.isEmpty();
            installFeatureSafely(
                    hook,
                    context,
                    hasBindings ? bindings : Collections.emptyMap(),
                    hasBindings ? "dexkit_scan" : "reflection_fallback"
            );
        }
    }

    /** 個別機能フックを例外隔離して組み込み、解決ソースを記録する。 */
    private void installFeatureSafely(
            FjHomeFeatureHook featureHook,
            HookContext context,
            Map<String, String> bindings,
            String resolverSource
    ) {
        try {
            if (featureHook.install(context, bindings)) {
                lastResolverSource = resolverSource;
            }
        } catch (Throwable throwable) {
            context.logError(
                    "機能フック [" + featureHook.getFeatureId() + "] の初期化に失敗しました",
                    throwable
            );
        }
    }

    private void scheduleGuardReport(
            boolean blocked,
            int strikes,
            long resetEpoch,
            String fallbackSource,
            long delayMs
    ) {
        guardScheduler.schedule(() -> {
            String source = (lastResolverSource != null && !lastResolverSource.isEmpty())
                    ? lastResolverSource
                    : fallbackSource;
            reportGuardStatusToApp(blocked, strikes, resetEpoch, source);
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    /** GuardStatusProvider 経由で FjHome Tweaks アプリ本体へクラッシュガード状態を報告する。 */
    private void reportGuardStatusToApp(
            boolean blocked,
            int strikes,
            long resetEpoch,
            String resolverSource
    ) {
        try {
            Context appContext = currentApplicationContext();
            if (appContext == null) {
                return;
            }
            Bundle extras = new Bundle();
            extras.putBoolean(GuardStatusProvider.KEY_BLOCKED, blocked);
            extras.putInt(GuardStatusProvider.KEY_STRIKES, strikes);
            extras.putInt(GuardStatusProvider.KEY_MODULE_VERSION, BuildConfig.VERSION_CODE);
            extras.putLong(GuardStatusProvider.KEY_RESET_EPOCH, resetEpoch);
            extras.putString(GuardStatusProvider.KEY_RESOLVER_SOURCE, resolverSource);

            appContext.getContentResolver().call(
                    GuardStatusProvider.contentUri(),
                    GuardStatusProvider.METHOD_REPORT_GUARD,
                    null,
                    extras
            );
        } catch (Throwable ignored) {
            // アプリ未起動・権限制約時でもホスト側へ影響させない
        }
    }

    @SuppressLint("PrivateApi")
    private static Context currentApplicationContext() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThreadClass.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object app = currentApplication.invoke(null);
            if (app instanceof Context) {
                return (Context) app;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String resolveProcessName(String fallbackPackage) {
        try {
            String processName = Application.getProcessName();
            if (processName != null && !processName.trim().isEmpty()) {
                return processName;
            }
        } catch (Throwable ignored) {
        }
        return fallbackPackage;
    }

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

    private static long readResetEpoch(SharedPreferences prefs) {
        if (prefs == null) {
            return 0L;
        }
        try {
            return prefs.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L);
        } catch (Throwable ignored) {
            return 0L;
        }
    }
}
