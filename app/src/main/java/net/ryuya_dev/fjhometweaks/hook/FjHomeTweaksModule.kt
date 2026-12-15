package net.ryuya_dev.fjhometweaks.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.util.Log
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.anim.ConcurrentCloseOpenController
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.dex.DexFeatureCache
import net.ryuya_dev.fjhometweaks.guard.CrashGuard
import net.ryuya_dev.fjhometweaks.guard.GuardStatusProvider

/**
 * FjHome Tweaks の Vector（libxposed API 102）エントリーポイント。
 *
 * 起動時にバージョン認識型 [CrashGuard] を評価し、連続クラッシュ時は自動でセーフモードへ移行して
 * ランチャーの無限クラッシュを防ぐ。正常時は [DexFeatureCache] のキャッシュヒット分を 0ms で即時フックし、
 * ミス分のみバックグラウンドで DexKit 解析する。また `onHotReloading` / `onHotReloaded` を実装し、
 * FjHome を再起動せずにモジュール更新を無停止で差し替えられる。
 */
class FjHomeTweaksModule : XposedModule() {
    @Volatile private var pendingFinalizeReload: (() -> Unit)? = null
    @Volatile private var hostVersionCode = 0L
    @Volatile private var wallpaperHook: MultiplePictureWallpaperFeatureHook? = null
    private val hooksInitialized = AtomicBoolean(false)
    private val reloadGeneration = AtomicInteger(0)
    private val scheduledTasks = CopyOnWriteArrayList<ScheduledFuture<*>>()

    /** 遅延 markHealthy と状態報告を行うデーモンスケジューラ。 */
    private val guardScheduler =
        ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "FjHomeTweaks-Guard").apply { isDaemon = true }
            }
            .apply {
                setKeepAliveTime(30, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
                removeOnCancelPolicy = true
            }

    /** キャッシュミス時の DexKit 解析をメインスレッド外で直列実行するワーカー。 */
    private val dexWorker =
        ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
                Thread(task, "FjHomeTweaks-Dex").apply { isDaemon = true }
            }
            .apply { allowCoreThreadTimeOut(true) }

    @Volatile private var hostPackageName: String? = null
    @Volatile private var hostClassLoader: ClassLoader? = null
    @Volatile private var hostApkPath: String? = null
    @Volatile private var hostDeDataDir: String? = null
    @Volatile private var hostDataDir: String? = null
    @Volatile private var hostProcessName: String? = null
    @Volatile private var hostSplitSourceDirs: List<String> = emptyList()
    @Volatile private var lastResolverSource: String = ""

    /**
     * 有効化する拡張機能フックの一覧を構築する。
     * 新機能を追加する際はここへ [FjHomeFeatureHook] 実装を追加する。
     */
    private fun createFeatureHooks(): List<FjHomeFeatureHook> =
        when (hostPackageName) {
            TweaksConfig.TARGET_PACKAGE -> listOf(OpenAnimationFeatureHook(), ParallelLaunchFeatureHook())
            TweaksConfig.SYSTEMUI_PACKAGE -> listOf(SystemUiParallelAnimFeatureHook())
            TweaksConfig.MPW_PACKAGE -> listOf(MultiplePictureWallpaperFeatureHook().also { wallpaperHook = it })
            else -> emptyList()
        }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        configureDexKitModuleSafely()
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName !in TweaksConfig.scopePackages) return
        if (!hooksInitialized.compareAndSet(false, true)) return

        val classLoader = param.classLoader
        val appInfo = param.applicationInfo
        hostPackageName = param.packageName
        hostVersionCode = resolveHostVersion(param.packageName, appInfo)
        hostClassLoader = classLoader
        hostApkPath = appInfo?.sourceDir
        hostDeDataDir = appInfo?.deviceProtectedDataDir
        hostDataDir = appInfo?.dataDir
        hostProcessName = resolveProcessName(param.packageName)
        hostSplitSourceDirs = appInfo?.splitSourceDirs?.filter { it.isNotBlank() }.orEmpty()

        val generation = reloadGeneration.incrementAndGet()
        initializeForHost(generation = generation, onHooksReady = null)
    }

    /**
     * ホットリロード開始前に遅延タスクと旧世代の非同期処理を無効化し、
     * 標準型のみで構成されたホスト情報を新世代モジュールへ引き継ぐ。
     */
    @Synchronized
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        pendingFinalizeReload?.invoke()
        val loader = hostClassLoader ?: return false
        reloadGeneration.incrementAndGet()
        cancelScheduledTasks()
        guardScheduler.shutdown()
        dexWorker.shutdown()
        wallpaperHook?.clearAllState()
        if (hostPackageName == TweaksConfig.TARGET_PACKAGE) {
            ParallelLaunchController.retire()
            ConcurrentCloseOpenController.retire()
        }

        param.setSavedInstanceState(
            arrayListOf<Any?>(
                loader,
                hostApkPath,
                hostDeDataDir,
                hostDataDir,
                hostProcessName,
                ArrayList(hostSplitSourceDirs),
                hostPackageName,
                hostVersionCode,
            ),
        )
        return true
    }

    /**
     * ホットリロード後に新世代フックを組み込み、組み込み完了時点で旧フックを無停止解除する。
     */
    @Synchronized
    override fun onHotReloaded(param: HotReloadedParam) {
        configureDexKitModuleSafely()

        val saved = param.savedInstanceState
        val savedList = saved as? List<*>
        val loader =
            when (saved) {
                is ClassLoader -> saved
                is List<*> -> saved.getOrNull(0) as? ClassLoader
                else -> null
            }

        if (loader == null) {
            unhookOldHandles(param.oldHookHandles)
            log(Log.WARN, TweaksConfig.LOG_TAG, "ホットリロード時の ClassLoader 復元に失敗しました")
            return
        }

        var apkPath = savedList?.getOrNull(1) as? String
        var deDataDir = savedList?.getOrNull(2) as? String
        var dataDir = savedList?.getOrNull(3) as? String
        val processName = (savedList?.getOrNull(4) as? String) ?: param.processName
        var splits = (savedList?.getOrNull(5) as? List<*>)?.mapNotNull { it as? String }.orEmpty()

        // 保存情報が欠落していた場合は現在の ApplicationInfo から補完
        val fallbackInfo = currentApplicationContext()?.applicationInfo
        if (fallbackInfo != null) {
            if (apkPath == null) apkPath = fallbackInfo.sourceDir
            if (deDataDir == null) deDataDir = fallbackInfo.deviceProtectedDataDir
            if (dataDir == null) dataDir = fallbackInfo.dataDir
            if (splits.isEmpty()) {
                splits = fallbackInfo.splitSourceDirs?.filter { it.isNotBlank() }.orEmpty()
            }
        }

        hostPackageName =
            savedList?.getOrNull(6) as? String
                ?: fallbackInfo?.packageName
                ?: processName.substringBefore(':').ifBlank { TweaksConfig.TARGET_PACKAGE }
        hostVersionCode = (savedList?.getOrNull(7) as? Long)?.takeIf { it > 0L }
            ?: resolveHostVersion(hostPackageName.orEmpty(), fallbackInfo)
        hostClassLoader = loader
        hostApkPath = apkPath
        hostDeDataDir = deDataDir
        hostDataDir = dataDir
        hostProcessName = processName.ifBlank { TweaksConfig.TARGET_PACKAGE }
        hostSplitSourceDirs = splits
        hooksInitialized.set(true)

        val oldHandles = param.oldHookHandles
        val finalized = AtomicBoolean(false)
        val finalizeReload = {
            if (finalized.compareAndSet(false, true)) {
                pendingFinalizeReload = null
                unhookOldHandles(oldHandles)
                log(
                    Log.INFO,
                    TweaksConfig.LOG_TAG,
                    "FJHOME_TWEAKS_HOT_RELOAD version=${BuildConfig.VERSION_CODE} pid=${Process.myPid()}",
                )
            }
        }

        pendingFinalizeReload = finalizeReload
        val generation = reloadGeneration.incrementAndGet()
        try {
            initializeForHost(generation = generation, onHooksReady = finalizeReload)
        } catch (error: Throwable) {
            finalizeReload()
            log(Log.ERROR, TweaksConfig.LOG_TAG, "ホットリロードの初期化に失敗しました", error)
        }
    }

    /** 通常起動・ホットリロード共通の初期化フロー（CrashGuard 評価 → DexKit 解決＆フック → 健全性監視）。 */
    @Synchronized
    private fun initializeForHost(generation: Int, onHooksReady: (() -> Unit)?) {
        val classLoader = hostClassLoader
        if (classLoader == null || reloadGeneration.get() != generation) {
            onHooksReady?.invoke()
            return
        }

        val remotePrefs = loadRemotePreferencesSafely()
        val resetEpoch = readResetEpoch(remotePrefs)
        val hostSignature =
            CrashGuard.hostSignatureForApk(
                apkPath = hostApkPath,
                hostVersionCode = hostVersionCode,
                splitSourceDirs = hostSplitSourceDirs.toTypedArray(),
            )
        val guardFile =
            CrashGuard.appFile(
                deviceProtectedDataDir = hostDeDataDir,
                dataDir = hostDataDir,
                processName = hostProcessName,
            )

        // クラッシュガード起動試行チェック（連続 3 回失敗時はセーフモードで自動スキップ）
        val begin =
            CrashGuard.beginAttempt(
                file = guardFile,
                hostSignature = hostSignature,
                moduleVersion = BuildConfig.VERSION_CODE,
                resetEpoch = resetEpoch,
            )
        if (!begin.allowed) {
            log(
                Log.WARN,
                TweaksConfig.LOG_TAG,
                "クラッシュ保護（セーフモード）発動中のためフックをスキップします (strikes=${begin.state.strikes})",
            )
            onHooksReady?.invoke()
            scheduleGuardReport(
                generation = generation,
                blocked = true,
                strikes = begin.state.strikes,
                resetEpoch = begin.state.resetEpoch,
                fallbackSource = "safe_mode",
                delayMs = 1500L,
            )
            return
        }

        val context = HookContext(this, classLoader, remotePrefs)
        val targetInfo =
            DexFeatureCache.TargetInfo(
                apkPath = hostApkPath,
                deviceProtectedDataDir = hostDeDataDir,
                dataDir = hostDataDir,
                processName = hostProcessName,
                hostVersionCode = hostVersionCode,
                splitSourceDirs = hostSplitSourceDirs,
            )

        val featureHooks = createFeatureHooks()
        val cacheMissedHooks = ArrayList<FjHomeFeatureHook>()

        // 1. キャッシュヒット分はメインスレッドをブロックせず即時フック適用
        for (featureHook in featureHooks) {
            // 壁紙はフレームワークの型だけを使うため、初回描画前に登録する。
            if (featureHook is MultiplePictureWallpaperFeatureHook) {
                installFeatureSafely(featureHook, context, emptyMap(), "reflection")
                continue
            }
            val cached = DexFeatureCache.readCachedFeature(featureHook.featureId, targetInfo)
            if (cached != null) {
                installFeatureSafely(
                    featureHook = featureHook,
                    context = context,
                    bindings = if (cached.ready) cached.bindings else emptyMap(),
                    resolverSource = if (cached.ready) "dexkit_cache" else "reflection_fallback",
                )
            } else {
                cacheMissedHooks += featureHook
            }
        }

        // 2. キャッシュミスがなければ即座に旧フック解除、ミスがある場合はバックグラウンド解析完了後に解除
        if (cacheMissedHooks.isEmpty()) {
            onHooksReady?.invoke()
        } else {
            dexWorker.execute {
                try {
                    if (reloadGeneration.get() != generation) return@execute
                    runDexBatchAndInstall(generation, cacheMissedHooks, targetInfo, context)
                } catch (error: Throwable) {
                    context.logError("DexKit 解析後のフック登録に失敗しました", error)
                } finally {
                    onHooksReady?.invoke()
                }
                if (reloadGeneration.get() == generation) {
                    reportGuardStatusToApp(
                        blocked = false,
                        strikes = CrashGuard.readState(guardFile).strikes,
                        resetEpoch = begin.state.resetEpoch,
                        resolverSource = lastResolverSource,
                    )
                }
            }
        }

        // 3. 一定時間の安定稼働後にストライク数をリセットし、UI へ健全状態を報告
        scheduledTasks +=
            guardScheduler.schedule(
                {
                    if (reloadGeneration.get() != generation) return@schedule
                    CrashGuard.markHealthy(
                        file = guardFile,
                        hostSignature = hostSignature,
                        moduleVersion = BuildConfig.VERSION_CODE,
                        resetEpoch = resetEpoch,
                    )
                    reportGuardStatusToApp(
                        blocked = false,
                        strikes = 0,
                        resetEpoch = resetEpoch,
                        resolverSource = lastResolverSource,
                    )
                },
                HEALTHY_DELAY_SECONDS,
                TimeUnit.SECONDS,
            )

        // 起動直後にも現在状態を軽く報告して UI の即時確認を補助
        scheduleGuardReport(
            generation = generation,
            blocked = false,
            strikes = begin.state.strikes,
            resetEpoch = begin.state.resetEpoch,
            fallbackSource = lastResolverSource,
            delayMs = 1500L,
        )
    }

    /** キャッシュミス機能群を 1 つの DexKitBridge でまとめて解析しフックを適用する。 */
    private fun runDexBatchAndInstall(
        generation: Int,
        missedHooks: List<FjHomeFeatureHook>,
        targetInfo: DexFeatureCache.TargetInfo,
        context: HookContext,
    ) {
        val scanners = missedHooks.associate { hook -> hook.featureId to hook::scanDexBindings }
        val resolvedMap = DexFeatureCache.resolveFeaturesBatch(scanners, targetInfo)
        // 解析中はロックを持たず、旧世代の失効と各フックの登録だけを直列化する。
        for (hook in missedHooks) {
            synchronized(this) {
                if (reloadGeneration.get() != generation) return
                val bindings = resolvedMap[hook.featureId].orEmpty()
                installFeatureSafely(
                    featureHook = hook,
                    context = context,
                    bindings = bindings,
                    resolverSource = if (bindings.isNotEmpty()) "dexkit_scan" else "reflection_fallback",
                )
            }
        }
    }

    /** 個別機能フックを例外隔離して組み込み、解決ソースを記録する。 */
    private fun installFeatureSafely(
        featureHook: FjHomeFeatureHook,
        context: HookContext,
        bindings: Map<String, String>,
        resolverSource: String,
    ) {
        runCatching { featureHook.install(context, bindings) }
            .onSuccess { ok ->
                if (!ok) return@onSuccess
                // 複数の機能のうち一つでも復元に失敗した場合は代替解決を優先して報告する。
                if (lastResolverSource != "reflection_fallback") {
                    lastResolverSource =
                        if (bindings.isNotEmpty() && !featureHook.lastUsedDexBinding) "reflection_fallback"
                        else resolverSource
                }
            }
            .onFailure { error ->
                context.logError(
                    "機能フック [${featureHook.featureId}] の初期化に失敗しました",
                    error,
                )
            }
    }

    private fun scheduleGuardReport(
        generation: Int,
        blocked: Boolean,
        strikes: Int,
        resetEpoch: Long,
        fallbackSource: String,
        delayMs: Long,
    ) {
        scheduledTasks +=
            guardScheduler.schedule(
                {
                    if (reloadGeneration.get() != generation) return@schedule
                    val source = lastResolverSource.ifEmpty { fallbackSource }
                    reportGuardStatusToApp(blocked, strikes, resetEpoch, source)
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
    }

    /** 登録済みの遅延スケジュールタスクをすべてキャンセルする。 */
    private fun cancelScheduledTasks() {
        for (future in scheduledTasks) {
            runCatching { future.cancel(false) }
        }
        scheduledTasks.clear()
    }

    /** ホットリロード前の旧 HookHandle 群を安全に解除する。 */
    private fun unhookOldHandles(oldHandles: List<HookHandle>?) {
        oldHandles?.forEach { handle ->
            runCatching { handle.unhook() }
                .onFailure { error -> log(Log.WARN, TweaksConfig.LOG_TAG, "旧フックの解除に失敗しました", error) }
        }
    }

    private fun configureDexKitModuleSafely() {
        runCatching { DexFeatureCache.configureModule(moduleApplicationInfo) }
            .onFailure { error ->
                log(Log.WARN, TweaksConfig.LOG_TAG, "モジュール ApplicationInfo の登録に失敗しました", error)
            }
    }

    /** GuardStatusProvider 経由で FjHome Tweaks アプリ本体へクラッシュガード状態を報告する。 */
    private fun reportGuardStatusToApp(
        blocked: Boolean,
        strikes: Int,
        resetEpoch: Long,
        resolverSource: String,
    ) {
        if (hostPackageName != TweaksConfig.TARGET_PACKAGE) return
        runCatching {
            val appContext = currentApplicationContext() ?: return
            val extras =
                Bundle().apply {
                    putBoolean(GuardStatusProvider.KEY_BLOCKED, blocked)
                    putInt(GuardStatusProvider.KEY_STRIKES, strikes)
                    putInt(GuardStatusProvider.KEY_MODULE_VERSION, BuildConfig.VERSION_CODE)
                    putLong(GuardStatusProvider.KEY_RESET_EPOCH, resetEpoch)
                    putString(GuardStatusProvider.KEY_RESOLVER_SOURCE, resolverSource)
                }
            appContext.contentResolver.call(
                GuardStatusProvider.contentUri(),
                GuardStatusProvider.METHOD_REPORT_GUARD,
                null,
                extras,
            )
        }
    }

    private fun loadRemotePreferencesSafely(): SharedPreferences? =
        runCatching { getRemotePreferences(TweaksConfig.PREFS_GROUP) }
            .onFailure { error ->
                log(
                    Log.WARN,
                    TweaksConfig.LOG_TAG,
                    "RemotePreferences の取得に失敗したため既定値で動作します",
                    error,
                )
            }
            .getOrNull()

    companion object {
        /** 起動後この秒数クラッシュせずに稼働すれば健全とみなしストライク数をリセットする */
        private const val HEALTHY_DELAY_SECONDS = 10L

        @SuppressLint("PrivateApi")
        private fun currentApplicationContext(): Context? =
            runCatching {
                    val activityThread = Class.forName("android.app.ActivityThread")
                    val method =
                        activityThread.getDeclaredMethod("currentApplication").apply {
                            isAccessible = true
                        }
                    method.invoke(null) as? Context
                }
                .getOrNull()

        private fun resolveHostVersion(packageName: String, info: ApplicationInfo?): Long {
            // Application 作成前の起動でもホストのバージョンを取得する。
            if (info != null) {
                runCatching { ApplicationInfo::class.java.getField("longVersionCode").getLong(info) }
                    .getOrNull()?.takeIf { it > 0L }?.let { return it }
            }
            return runCatching {
                currentApplicationContext()?.packageManager
                    ?.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
                    ?.longVersionCode
            }.getOrNull() ?: 0L
        }

        private fun resolveProcessName(fallbackPackage: String): String =
            runCatching { Application.getProcessName() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() } ?: fallbackPackage

        private fun readResetEpoch(prefs: SharedPreferences?): Long =
            runCatching { prefs?.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L) ?: 0L }
                .getOrDefault(0L)
    }
}
