package net.ryuya_dev.fjhometweaks.hook;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import net.ryuya_dev.fjhometweaks.BuildConfig;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;
import net.ryuya_dev.fjhometweaks.dex.DexFeatureCache;
import net.ryuya_dev.fjhometweaks.guard.CrashGuard;
import net.ryuya_dev.fjhometweaks.guard.GuardStatusProvider;

/**
 * FjHome Tweaks の Vector（libxposed API 102）エントリーポイント。
 *
 * <p>起動時にバージョン認識型 {@link CrashGuard} を評価し、連続クラッシュ時は自動でセーフモードへ
 * 移行してランチャーの無限クラッシュを防ぐ。正常時は {@link DexFeatureCache} のキャッシュヒット分を
 * 0ms で即時フックし、ミス分のみバックグラウンドで DexKit 解析する。
 * また {@code onHotReloading} / {@code onHotReloaded} を実装し、FjHome を再起動せずに
 * モジュール更新を無停止で差し替えられる。</p>
 */
public final class FjHomeTweaksModule extends XposedModule {

    /** 起動後この秒数クラッシュせずに稼働すれば健全とみなしストライク数をリセットする */
    private static final long HEALTHY_DELAY_SECONDS = 10L;

    private final AtomicBoolean hooksInitialized = new AtomicBoolean(false);
    private final AtomicInteger reloadGeneration = new AtomicInteger(0);
    private final CopyOnWriteArrayList<ScheduledFuture<?>> scheduledTasks =
            new CopyOnWriteArrayList<>();

    /** 遅延 markHealthy と状態報告を行うデーモンスケジューラ。 */
    private final ScheduledThreadPoolExecutor guardScheduler = createGuardScheduler();

    /** キャッシュミス時の DexKit 解析をメインスレッド外で直列実行するワーカー。 */
    private final ThreadPoolExecutor dexWorker = createDexWorker();

    private volatile ClassLoader hostClassLoader;
    private volatile String hostApkPath;
    private volatile String hostDeDataDir;
    private volatile String hostDataDir;
    private volatile String hostProcessName;
    private volatile String[] hostSplitSourceDirs;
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
        configureDexKitModuleSafely();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TweaksConfig.TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        if (!hooksInitialized.compareAndSet(false, true)) {
            return;
        }

        ClassLoader classLoader = param.getClassLoader();
        if (classLoader == null) {
            log(Log.WARN, TweaksConfig.LOG_TAG, "FjHome の ClassLoader を取得できなかったためフックを中止しました");
            hooksInitialized.set(false);
            return;
        }

        ApplicationInfo appInfo = param.getApplicationInfo();
        String processName = resolveProcessName(param.getPackageName());

        hostClassLoader = classLoader;
        hostApkPath = appInfo != null ? appInfo.sourceDir : null;
        hostDeDataDir = appInfo != null ? appInfo.deviceProtectedDataDir : null;
        hostDataDir = appInfo != null ? appInfo.dataDir : null;
        hostProcessName = processName;
        hostSplitSourceDirs = appInfo != null ? appInfo.splitSourceDirs : null;

        int generation = reloadGeneration.incrementAndGet();
        initializeForHost(generation, null);
    }

    /**
     * ホットリロード開始前に遅延タスクと旧世代の非同期処理を無効化し、
     * 標準型のみで構成されたホスト情報を新世代モジュールへ引き継ぐ。
     */
    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        ClassLoader loader = hostClassLoader;
        if (loader == null) {
            return false;
        }

        reloadGeneration.incrementAndGet();
        cancelScheduledTasks();

        ArrayList<Object> state = new ArrayList<>(6);
        state.add(loader);
        state.add(hostApkPath);
        state.add(hostDeDataDir);
        state.add(hostDataDir);
        state.add(hostProcessName);
        state.add(hostSplitSourceDirs != null
                ? new ArrayList<>(Arrays.asList(hostSplitSourceDirs))
                : new ArrayList<String>());

        param.setSavedInstanceState(state);
        return true;
    }

    /**
     * ホットリロード後に新世代フックを組み込み、組み込み完了時点で旧フックを無停止解除する。
     */
    @Override
    public void onHotReloaded(HotReloadedParam param) {
        configureDexKitModuleSafely();

        Object saved = param.getSavedInstanceState();
        ClassLoader loader = null;
        String apkPath = null;
        String deDataDir = null;
        String dataDir = null;
        String processName = param.getProcessName();
        String[] splitDirs = null;

        if (saved instanceof ClassLoader) {
            loader = (ClassLoader) saved;
        } else if (saved instanceof List<?>) {
            List<?> list = (List<?>) saved;
            if (list.size() > 0 && list.get(0) instanceof ClassLoader) {
                loader = (ClassLoader) list.get(0);
            }
            if (list.size() > 1 && list.get(1) instanceof String) {
                apkPath = (String) list.get(1);
            }
            if (list.size() > 2 && list.get(2) instanceof String) {
                deDataDir = (String) list.get(2);
            }
            if (list.size() > 3 && list.get(3) instanceof String) {
                dataDir = (String) list.get(3);
            }
            if (list.size() > 4 && list.get(4) instanceof String) {
                processName = (String) list.get(4);
            }
            if (list.size() > 5 && list.get(5) instanceof List<?>) {
                List<?> rawSplits = (List<?>) list.get(5);
                List<String> validSplits = new ArrayList<>();
                for (Object item : rawSplits) {
                    if (item instanceof String && !((String) item).isEmpty()) {
                        validSplits.add((String) item);
                    }
                }
                splitDirs = validSplits.toArray(new String[0]);
            }
        }

        if (loader == null) {
            unhookOldHandles(param.getOldHookHandles());
            log(Log.WARN, TweaksConfig.LOG_TAG, "ホットリロード時の ClassLoader 復元に失敗しました");
            return;
        }

        // 保存情報が欠落していた場合は現在の ApplicationInfo から補完
        Context currentApp = currentApplicationContext();
        if (currentApp != null) {
            ApplicationInfo fallbackInfo = currentApp.getApplicationInfo();
            if (apkPath == null) {
                apkPath = fallbackInfo.sourceDir;
            }
            if (deDataDir == null) {
                deDataDir = fallbackInfo.deviceProtectedDataDir;
            }
            if (dataDir == null) {
                dataDir = fallbackInfo.dataDir;
            }
            if (splitDirs == null) {
                splitDirs = fallbackInfo.splitSourceDirs;
            }
        }

        hostClassLoader = loader;
        hostApkPath = apkPath;
        hostDeDataDir = deDataDir;
        hostDataDir = dataDir;
        hostProcessName = processName != null ? processName : TweaksConfig.TARGET_PACKAGE;
        hostSplitSourceDirs = splitDirs;
        hooksInitialized.set(true);

        AtomicBoolean finalized = new AtomicBoolean(false);
        Runnable finalizeReload = () -> {
            if (finalized.compareAndSet(false, true)) {
                unhookOldHandles(param.getOldHookHandles());
                log(
                        Log.INFO,
                        TweaksConfig.LOG_TAG,
                        "FJHOME_TWEAKS_HOT_RELOAD version=" + BuildConfig.VERSION_CODE
                                + " pid=" + Process.myPid()
                );
            }
        };

        int generation = reloadGeneration.incrementAndGet();
        initializeForHost(generation, finalizeReload);
    }

    /**
     * 通常起動・ホットリロード共通の初期化フロー（CrashGuard 評価 → DexKit 解決＆フック → 健全性監視）。
     */
    private void initializeForHost(int generation, Runnable onHooksReady) {
        ClassLoader classLoader = hostClassLoader;
        if (classLoader == null) {
            if (onHooksReady != null) {
                onHooksReady.run();
            }
            return;
        }

        SharedPreferences remotePrefs = loadRemotePreferencesSafely();
        long resetEpoch = readResetEpoch(remotePrefs);

        String hostSignature = CrashGuard.hostSignatureForApk(
                hostApkPath,
                0L,
                hostSplitSourceDirs
        );
        File guardFile = CrashGuard.appFile(
                null,
                hostDeDataDir,
                hostDataDir,
                hostProcessName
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
            if (onHooksReady != null) {
                onHooksReady.run();
            }
            scheduleGuardReport(
                    generation,
                    true,
                    begin.state.strikes,
                    begin.state.resetEpoch,
                    "safe_mode",
                    1500L
            );
            return;
        }

        HookContext context = new HookContext(this, classLoader, remotePrefs);
        DexFeatureCache.TargetInfo targetInfo = new DexFeatureCache.TargetInfo(
                hostApkPath,
                hostDeDataDir,
                hostDataDir,
                hostProcessName,
                0L,
                hostSplitSourceDirs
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

        // 2. キャッシュミスがなければ即座に旧フック解除、ミスがある場合はバックグラウンド解析完了後に解除
        if (cacheMissedHooks.isEmpty()) {
            if (onHooksReady != null) {
                onHooksReady.run();
            }
        } else {
            dexWorker.execute(() -> {
                if (reloadGeneration.get() != generation) {
                    return;
                }
                runDexBatchAndInstall(generation, cacheMissedHooks, targetInfo, context);
                if (reloadGeneration.get() == generation && onHooksReady != null) {
                    onHooksReady.run();
                }
            });
        }

        // 3. 一定時間の安定稼働後にストライク数をリセットし、UI へ健全状態を報告
        ScheduledFuture<?> healthyTask = guardScheduler.schedule(() -> {
            if (reloadGeneration.get() != generation) {
                return;
            }
            CrashGuard.markHealthy(
                    guardFile,
                    hostSignature,
                    BuildConfig.VERSION_CODE,
                    resetEpoch
            );
            reportGuardStatusToApp(false, 0, resetEpoch, lastResolverSource);
        }, HEALTHY_DELAY_SECONDS, TimeUnit.SECONDS);
        scheduledTasks.add(healthyTask);

        // 起動直後にも現在状態を軽く報告して UI の即時確認を補助
        scheduleGuardReport(
                generation,
                false,
                begin.state.strikes,
                begin.state.resetEpoch,
                lastResolverSource,
                1500L
        );
    }

    /** キャッシュミス機能群を 1 つの DexKitBridge でまとめて解析しフックを適用する。 */
    private void runDexBatchAndInstall(
            int generation,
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

        if (reloadGeneration.get() != generation) {
            return;
        }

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
            int generation,
            boolean blocked,
            int strikes,
            long resetEpoch,
            String fallbackSource,
            long delayMs
    ) {
        ScheduledFuture<?> task = guardScheduler.schedule(() -> {
            if (reloadGeneration.get() != generation) {
                return;
            }
            String source = (lastResolverSource != null && !lastResolverSource.isEmpty())
                    ? lastResolverSource
                    : fallbackSource;
            reportGuardStatusToApp(blocked, strikes, resetEpoch, source);
        }, delayMs, TimeUnit.MILLISECONDS);
        scheduledTasks.add(task);
    }

    /** 登録済みの遅延スケジュールタスクをすべてキャンセルする。 */
    private void cancelScheduledTasks() {
        for (ScheduledFuture<?> future : scheduledTasks) {
            try {
                future.cancel(false);
            } catch (Throwable ignored) {
            }
        }
        scheduledTasks.clear();
    }

    /** ホットリロード前の旧 HookHandle 群を安全に解除する。 */
    private void unhookOldHandles(List<XposedInterface.HookHandle> oldHandles) {
        if (oldHandles == null) {
            return;
        }
        for (XposedInterface.HookHandle handle : oldHandles) {
            try {
                handle.unhook();
            } catch (Throwable error) {
                log(Log.WARN, TweaksConfig.LOG_TAG, "旧フックの解除に失敗しました", error);
            }
        }
    }

    private void configureDexKitModuleSafely() {
        try {
            DexFeatureCache.configureModule(getModuleApplicationInfo());
        } catch (Throwable throwable) {
            log(Log.WARN, TweaksConfig.LOG_TAG, "モジュール ApplicationInfo の登録に失敗しました", throwable);
        }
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
