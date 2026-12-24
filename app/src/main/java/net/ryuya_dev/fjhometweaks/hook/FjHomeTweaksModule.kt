package net.ryuya_dev.fjhometweaks.hook

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.FileDeoptCacheStore
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.PendingOldHooks
import dev.ryuya.xposedkit.ProcessGuards
import dev.ryuya.xposedkit.UnlockGate
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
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
import net.ryuya_dev.fjhometweaks.guard.Health
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard
import net.ryuya_dev.fjhometweaks.guard.ServerGeneration
import net.ryuya_dev.fjhometweaks.guard.VectorBaseline
import net.ryuya_dev.fjhometweaks.guard.VectorReport
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyGate
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState

/**
 * FjHome Tweaks の Vector（libxposed API 102）エントリーポイント。
 *
 * 起動時にバージョン認識型 [CrashGuard] を評価し、連続クラッシュ時は自動でセーフモードへ移行して
 * ランチャーの無限クラッシュを防ぐ。正常時は [DexFeatureCache] のキャッシュヒット分を 0ms で即時フックし、
 * ミス分のみバックグラウンドで DexKit 解析する。また `onHotReloading` / `onHotReloaded` を実装し、
 * FjHome を再起動せずにモジュール更新を差し替えられる。
 */
class FjHomeTweaksModule internal constructor(
    private val readServer: () -> ServerGeneration?,
    private val processNameProvider: () -> String? = ::currentProcessName,
    private val isIsolatedProvider: () -> Boolean = ProcessGuards::isIsolatedProcess,
) : XposedModule() {
    // 末尾ラムダだけでサーバーの取得処理を渡す呼び出しにも対応する。
    internal constructor(readServer: () -> ServerGeneration?) : this(readServer, ::currentProcessName)
    constructor() : this({ ServerGeneration.current() })

    private val hotReloadGate = HotReloadGate {
        log(Log.WARN, TweaksConfig.LOG_TAG, "ホットリロード退避処理に失敗しました", it)
    }.apply { track() }
    private val pendingOldHooks = PendingOldHooks {
        log(Log.WARN, TweaksConfig.LOG_TAG, "旧フックの解除に失敗しました", it)
    }

    init {
        hotReloadGate.addRetireAction { pendingOldHooks.unhookAll() }
    }

    private val health = RuntimeHealthGuard()
    private val healthScheduler = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "FjHomeTweaks-Health").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var hookContext: HookContext? = null
    private var attemptId: String? = null
    @Volatile private var parallelHook: ParallelLaunchFeatureHook? = null
    @Volatile private var systemUiHook: SystemUiParallelAnimFeatureHook? = null
    @Volatile private var hostVersionCode = 0L
    @Volatile private var wallpaperHook: MultiplePictureWallpaperFeatureHook? = null
    private val hooksInitialized = AtomicBoolean(false)
    private val reloadGeneration = AtomicInteger(0)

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
            TweaksConfig.TARGET_PACKAGE -> listOf(OpenAnimationFeatureHook(), ParallelLaunchFeatureHook().also { parallelHook = it })
            TweaksConfig.SYSTEMUI_PACKAGE -> listOf(SystemUiParallelAnimFeatureHook().also { systemUiHook = it })
            TweaksConfig.MPW_PACKAGE -> listOf(MultiplePictureWallpaperFeatureHook().also { wallpaperHook = it })
            else -> emptyList()
        }

    @Volatile private var initialServer = readServer()
    @Volatile private var sharedServer: ServerGeneration? = null
    private val bootStamp by lazy { VectorBaseline.bootStamp() }
    @Volatile private var vectorReport: VectorReport? = null
    private var observedPrefs: SharedPreferences? = null
    private var pendingInitialization: Runnable? = null
    private val safetyListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == VectorSafetyGate.KEY || key == VectorSafetyGate.BASELINE_KEY || key == null) {
            synchronized(this) {
                if (observedPrefs !== prefs) return@synchronized
                readSafety(prefs, reportChanged = key == VectorSafetyGate.KEY)
                health.vectorBlocked = !hostAllowed()
                if (health.vectorBlocked) parallelHook?.clearReopen("vector-blocked")
                else {
                    pendingInitialization?.let { Handler(Looper.getMainLooper()).post(it) }
                    pendingInitialization = null
                }
            }
        }
    }

    private fun readSafety(prefs: SharedPreferences, reportChanged: Boolean = false) {
        val saved = runCatching { VectorReport.parse(prefs.getString(VectorSafetyGate.KEY, null)) }.getOrNull()
        // 基準値だけの更新で前回起動時の正常判定を再利用しない。
        vectorReport = VectorSafetyGate.merge(vectorReport, saved?.takeIf {
            reportChanged || it.state == VectorSafetyState.CONTAMINATED || it == vectorReport
        })
        val baseline = runCatching {
            VectorBaseline.parse(prefs.getString(VectorSafetyGate.BASELINE_KEY, null))
        }.getOrNull()
        if (baseline != null && baseline.matches(bootStamp, null)) sharedServer = baseline.server
    }

    private fun hostState(server: ServerGeneration?): VectorSafetyState {
        // ホストが再生成された場合も、管理画面の初回観測と比較する。
        val previous = sharedServer?.takeIf { it != server } ?: initialServer
        return VectorSafetyGate.state(server, vectorReport, previous)
    }

    private fun hostAllowed(): Boolean {
        val server = readServer()
        if (initialServer == null && server?.normalStart == true) initialServer = server
        return VectorSafetyGate.allowHost(hostState(server), server)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName !in TweaksConfig.scopePackages) return
        val processName = processNameProvider()
        if (!ProcessGuards.isEligibleAppProcess(
                packageName = param.packageName,
                processName = processName,
                isFirstPackage = param.isFirstPackage,
                requireMainProcess = param.packageName != TweaksConfig.MPW_PACKAGE,
                isolated = isIsolatedProvider(),
            )
        ) return
        if (!hooksInitialized.compareAndSet(false, true)) return

        val classLoader = param.classLoader
        val appInfo = param.applicationInfo
        hostPackageName = param.packageName
        hostVersionCode = resolveHostVersion(param.packageName, appInfo)
        hostClassLoader = classLoader
        hostApkPath = appInfo?.sourceDir
        hostDeDataDir = appInfo?.deviceProtectedDataDir
        hostDataDir = appInfo?.dataDir
        hostProcessName = processName?.takeIf { it.isNotBlank() } ?: param.packageName
        hostSplitSourceDirs = appInfo?.splitSourceDirs?.filter { it.isNotBlank() }.orEmpty()

        val generation = reloadGeneration.incrementAndGet()
        initializeForHost(generation)
    }

    /**
     * ホスト情報の保存が成功した場合だけ、旧世代の監視と非同期処理を停止する。
     */
    @Synchronized
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // 旧フックや実行中のタスクに触れる前に判定する。ここでは共有メモリと配信済みの値しか読まない。
        if (hotReloadGate.isRetired) return false
        val server = readServer()
        val state = hostState(server)
        if (!VectorSafetyGate.allowHotReload(state, server, health.tripped)) return false
        val loader = hostClassLoader ?: return false
        val paused = health.bypass
        val released = AtomicBoolean(false)
        var savedNow = false
        val retired = hotReloadGate.tryRetire {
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
                    attemptId,
                    paused,
                    released,
                    vectorReport?.encode(),
                ),
            )
            savedNow = true
        }
        if (!retired || !savedNow) return false

        runCatching { observedPrefs?.unregisterOnSharedPreferenceChangeListener(safetyListener) }
        observedPrefs = null
        pendingInitialization = null
        health.retire()
        reloadGeneration.incrementAndGet()
        healthScheduler.shutdownNow()
        guardScheduler.shutdownNow()
        dexWorker.shutdownNow()
        hookContext?.close()
        wallpaperHook?.clearAllState()
        systemUiHook?.restore()
        if (hostPackageName == TweaksConfig.TARGET_PACKAGE) {
            parallelHook?.clearReopen("retire")
            ParallelLaunchController.retire()
            ConcurrentCloseOpenController.retire()
            // 別スレッドからの更新でもメイン側の後片付けを追い越さない。
            if (Looper.myLooper() == Looper.getMainLooper()) released.set(true)
            else Handler(Looper.getMainLooper()).post { released.set(true) }
        } else released.set(true)

        return true
    }

    /**
     * 新世代の初期化が完了するか中断した時点で、旧世代のフックを解除する。
     */
    @Synchronized
    override fun onHotReloaded(param: HotReloadedParam) {
        pendingOldHooks.track(param.oldHookHandles.orEmpty())
        try {
            restoreAndInitializeHost(param)
        } catch (error: Throwable) {
            // 引き継ぎ情報の取得やメインスレッドへの投稿自体が失敗した場合も解除する。
            pendingOldHooks.unhookAll()
            log(Log.ERROR, TweaksConfig.LOG_TAG, "ホットリロード状態の復元に失敗しました", error)
        }
    }

    private fun restoreAndInitializeHost(param: HotReloadedParam) {
        val saved = param.savedInstanceState
        val savedList = saved as? List<*>
        val loader =
            when (saved) {
                is ClassLoader -> saved
                is List<*> -> saved.getOrNull(0) as? ClassLoader
                else -> null
            }

        if (loader == null) {
            pendingOldHooks.unhookAll()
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
        hostProcessName = processName.ifBlank { hostPackageName ?: TweaksConfig.TARGET_PACKAGE }
        hostSplitSourceDirs = splits
        hooksInitialized.set(true)

        val generation = reloadGeneration.incrementAndGet()
        val previousId = savedList?.getOrNull(8) as? String
        val paused = savedList?.getOrNull(9) == true
        val released = savedList?.getOrNull(10) as? AtomicBoolean
        // 旧版からの更新時も、管理画面が今回の要求に添えた判定と配信済みの値を照合する。
        vectorReport = VectorReport.parse(savedList?.getOrNull(11) as? String)
            ?: runCatching { VectorReport.parse(param.extras?.getString(VectorSafetyGate.KEY)) }.getOrNull()
        val initialize = Runnable {
            if (reloadGeneration.get() != generation || hotReloadGate.isRetired) {
                pendingOldHooks.unhookAll()
                return@Runnable
            }
            var handedOff = false
            try {
                handedOff = initializeForHost(generation, reloading = true, priorAttemptId = previousId, paused = paused)
                log(Log.INFO, TweaksConfig.LOG_TAG,
                    "FJHOME_TWEAKS_HOT_RELOAD version=${BuildConfig.VERSION_CODE} pid=${Process.myPid()}")
            } catch (error: Throwable) {
                log(Log.ERROR, TweaksConfig.LOG_TAG, "ホットリロードの初期化に失敗しました", error)
            } finally {
                if (!handedOff) pendingOldHooks.unhookAll()
            }
        }
        if (released?.get() == false) {
            if (!Handler(Looper.getMainLooper()).post(initialize)) pendingOldHooks.unhookAll()
        } else initialize.run()
    }

    /** 旧フックの解除を非同期の解析ワーカーに引き渡した場合だけ真を返す。 */
    @Synchronized
    private fun initializeForHost(
        generation: Int,
        reloading: Boolean = false,
        priorAttemptId: String? = null,
        paused: Boolean = false,
    ): Boolean {
        val classLoader = hostClassLoader ?: return false
        if (reloadGeneration.get() != generation || hotReloadGate.isRetired) return false

        // 既存の設定配信を利用し、ホストから検査要求や追加の同期問い合わせを行わない。
        val remotePrefs = observeRemotePreferences()
        health.vectorBlocked = !hostAllowed()
        if (health.vectorBlocked) {
            pendingInitialization = Runnable {
                runCatching { initializeForHost(generation, reloading, priorAttemptId, paused) }
                    .onFailure { log(Log.ERROR, TweaksConfig.LOG_TAG, "検査後の初期化に失敗しました", it) }
            }
            if (remotePrefs == null) {
                scheduleAfterUnlock(generation) {
                    // 設定が取得できなかった場合は検査結果の通知自体を受け取れない。
                    if (pendingInitialization != null && observeRemotePreferences() != null) {
                        health.vectorBlocked = !hostAllowed()
                        if (!health.vectorBlocked) {
                            val retry = pendingInitialization
                            pendingInitialization = null
                            retry?.run()
                        }
                    }
                }
            }
            return false
        }
        configureDexKitModuleSafely()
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
                pid = Process.myPid(),
                previousExit = if (reloading) null else previousExit(),
                reloading = reloading,
                priorAttemptId = priorAttemptId,
            )
        attemptId = begin.state.attemptId.takeIf { begin.allowed }
        if (!begin.allowed) {
            log(
                Log.WARN,
                TweaksConfig.LOG_TAG,
                "クラッシュ保護（セーフモード）発動中のためフックをスキップします (strikes=${begin.state.strikes})",
            )
            scheduleGuardReport(
                generation = generation,
                blocked = true,
                strikes = begin.state.strikes,
                resetEpoch = begin.state.resetEpoch,
                fallbackSource = "safe_mode",
                delayMs = 1500L,
            )
            return false
        }
        health.start(healthScheduler, ::currentApplicationContext, paused || begin.temporaryPause) { status ->
            if (reloadGeneration.get() == generation) {
                if (status != Health.NORMAL) wallpaperHook?.clearCaches()
                if (status == Health.STOPPED) {
                    systemUiHook?.restore()
                    if (hostPackageName == TweaksConfig.TARGET_PACKAGE) {
                        parallelHook?.clearReopen("health-stopped")
                        ParallelLaunchController.suspendSessions()
                        ConcurrentCloseOpenController.suspendSessions()
                    }
                } else systemUiHook?.resume()
            }
        }

        val sanitizedPkg = CrashGuard.sanitizeProcessName(hostPackageName)
        val sanitizedProc = CrashGuard.sanitizeProcessName(hostProcessName)
        val cacheStore = CrashGuard.resolveDeviceProtectedFilesDir(
            deviceProtectedDataDir = hostDeDataDir,
            dataDir = hostDataDir,
        )?.let {
            FileDeoptCacheStore(File(it, CrashGuard.GUARD_DIR_NAME), "deopt_cache_$sanitizedProc.properties")
        }
        val deoptSession = AutoDeoptSession(
            module = this,
            loader = classLoader,
            moduleInfo = runCatching { moduleApplicationInfo }.getOrNull(),
            moduleVersion = BuildConfig.VERSION_CODE,
            feature = "fjhometweaks_$sanitizedPkg",
            logTag = TweaksConfig.LOG_TAG,
            cacheStore = cacheStore,
            onDiagnostic = { tag, msg -> log(Log.INFO, tag, "deopt: $msg") },
            onError = { msg, err -> log(Log.WARN, TweaksConfig.LOG_TAG, "deopt: $msg", err) },
        )
        val context = HookContext(this, classLoader, remotePrefs, health, deoptSession, hotReloadGate)
        hookContext = context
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

        // 解析や登録に要した時間は正常稼働時間に含めない。
        fun scheduleHealthy() {
            val pauses = health.pauses
            val running = !health.bypass
            guardScheduler.schedule(
                {
                    val healthy = synchronized(this) {
                        if (reloadGeneration.get() != generation) return@schedule
                        if (!running || health.bypass || health.pauses != pauses) {
                            scheduleHealthy()
                            return@schedule
                        }
                        CrashGuard.markHealthy(guardFile, begin.state.attemptId)
                    }
                    if (healthy) reportGuardStatusToApp(false, 0, begin.state.resetEpoch, lastResolverSource)
                },
                HEALTHY_DELAY_SECONDS,
                TimeUnit.SECONDS,
            )
        }

        fun hooksReady() = synchronized(this) {
            if (!canInstall(generation)) return@synchronized
            scheduleAutoDeopt(generation, context)
            scheduleHealthy()
            scheduleGuardReport(generation, false, begin.state.strikes, begin.state.resetEpoch,
                lastResolverSource, 1500L)
        }

        if (cacheMissedHooks.isEmpty()) {
            hooksReady()
            return false
        }
        return runCatching {
            dexWorker.execute {
                pendingOldHooks.unhookAfter {
                    try {
                        if (!canInstall(generation)) return@unhookAfter
                        val completed = runDexBatchAndInstall(generation, cacheMissedHooks, targetInfo, context)
                        if (completed) hooksReady()
                    } catch (error: Throwable) {
                        if (reloadGeneration.get() == generation) context.logError("DexKit 解析後のフック登録に失敗しました", error)
                    }
                }
            }
        }.onFailure { context.logError("DexKit 解析の開始に失敗しました", it) }.isSuccess
    }

    private fun observeRemotePreferences(): SharedPreferences? =
        observedPrefs ?: loadRemotePreferencesSafely()?.also { prefs ->
            observedPrefs = prefs
            runCatching { prefs.registerOnSharedPreferenceChangeListener(safetyListener) }
            readSafety(prefs)
        }

    private fun reconnectRemotePreferencesIfNeeded(context: HookContext) {
        if (observedPrefs != null) return
        val prefs = observeRemotePreferences() ?: return
        health.vectorBlocked = !hostAllowed()
        context.attachRemotePreferences(prefs)
    }

    private fun scheduleAutoDeopt(generation: Int, context: HookContext) {
        scheduleAfterUnlock(generation) { appContext ->
            if (!health.bypass) {
                reconnectRemotePreferencesIfNeeded(context)
                context.scheduleDeopt(appContext)
            }
        }
    }

    /** 起動直後で Application が未生成の場合に限り、登録完了から 1.5 秒後と 5 秒後に再試行する。 */
    private fun scheduleAfterUnlock(generation: Int, action: (Context) -> Unit) {
        val offsetsMs = longArrayOf(0L, 1500L, 5000L)
        fun attempt(index: Int) {
            if (reloadGeneration.get() != generation || hotReloadGate.isRetired) return
            val appContext = currentApplicationContext()
            if (appContext != null) {
                runCatching {
                    val handle = UnlockGate.whenUnlocked(appContext) {
                        hotReloadGate.runOrBypass(bypass = {}) {
                            synchronized(this) {
                                if (reloadGeneration.get() == generation) action(appContext)
                            }
                        }
                    }
                    hotReloadGate.addRetireAction(handle)
                }.onFailure { log(Log.WARN, TweaksConfig.LOG_TAG, "アンロック後の処理を設定できませんでした", it) }
                return
            }
            val nextMs = offsetsMs.getOrNull(index + 1) ?: return
            guardScheduler.schedule(
                { synchronized(this) { attempt(index + 1) } },
                nextMs - offsetsMs[index],
                TimeUnit.MILLISECONDS,
            )
        }
        attempt(0)
    }

    /** 起動初期に Application がまだ無ければ、システムのコンテキストから管理サービスだけを取得する。 */
    @SuppressLint("PrivateApi")
    private fun previousExit(): CrashGuard.PreviousExit? = runCatching {
        val context = currentApplicationContext() ?: run {
            val type = Class.forName("android.app.ActivityThread")
            val thread = type.getDeclaredMethod("currentActivityThread").invoke(null)
            type.getDeclaredMethod("getSystemContext").invoke(thread) as? Context
        }
        val manager = context?.getSystemService(ActivityManager::class.java) ?: return null
        val exit = manager.getHistoricalProcessExitReasons(hostPackageName, 0, 16)
            .filter { it.processName == hostProcessName }.maxByOrNull { it.timestamp } ?: return null
        CrashGuard.PreviousExit(exit.pid, exit.timestamp, exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY)
    }.getOrNull()

    private fun canInstall(generation: Int): Boolean =
        reloadGeneration.get() == generation && !hotReloadGate.isRetired &&
            !Thread.currentThread().isInterrupted && !health.vectorBlocked && hostAllowed()

    /** キャッシュミス機能群を 1 つの DexKitBridge でまとめて解析しフックを適用する。 */
    private fun runDexBatchAndInstall(
        generation: Int,
        missedHooks: List<FjHomeFeatureHook>,
        targetInfo: DexFeatureCache.TargetInfo,
        context: HookContext,
    ): Boolean {
        val scanners = missedHooks.associate { hook -> hook.featureId to hook::scanDexBindings }
        var cancelled = false
        val resolvedMap = DexFeatureCache.resolveFeaturesBatch(scanners, targetInfo) {
            if (!canInstall(generation)) cancelled = true
            !cancelled
        }
        // 一度でも中断された解析は、直後に停止条件が解消しても完了扱いにしない。
        if (cancelled) return false
        // 解析中はロックを持たず、旧世代の失効と各フックの登録だけを直列化する。
        for (hook in missedHooks) {
            synchronized(this) {
                if (!canInstall(generation)) return false
                val bindings = resolvedMap[hook.featureId].orEmpty()
                installFeatureSafely(
                    featureHook = hook,
                    context = context,
                    bindings = bindings,
                    resolverSource = if (bindings.isNotEmpty()) "dexkit_scan" else "reflection_fallback",
                )
            }
        }
        return canInstall(generation)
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
        if (health.suppressWork || hostPackageName != TweaksConfig.TARGET_PACKAGE) return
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
            if (health.suppressWork) return
            appContext.contentResolver.acquireUnstableContentProviderClient(GuardStatusProvider.contentUri())
                ?.use { client ->
                    if (!health.suppressWork) client.call(GuardStatusProvider.METHOD_REPORT_GUARD, null, extras)
                }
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

        private fun currentProcessName(): String? =
            runCatching { Application.getProcessName() }.getOrNull()

        private fun readResetEpoch(prefs: SharedPreferences?): Long =
            runCatching { prefs?.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L) ?: 0L }
                .getOrDefault(0L)
    }
}
