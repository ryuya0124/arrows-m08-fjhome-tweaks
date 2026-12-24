package net.ryuya_dev.fjhometweaks.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyGate
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState

/** 管理画面を開いている間だけ検査を行い、設定取得・再読込・書き込みを直列化する。 */
internal object VectorServiceHolder {
    data class Snapshot(
        val framework: String,
        val version: String,
        val api: Int,
        val scope: List<String>,
        val targets: List<HookedTarget>?,
        val preferences: Map<String, *>?,
    )

    fun interface Listener {
        fun render(snapshot: Snapshot?, result: VectorDiagnostics.Result?)
    }

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "FjHomeTweaks-Vector") }
    private val generation = AtomicLong()
    /** 強制更新で無視できるのは過去の試行記録だけ。直列ワーカー上で判定と予約をまとめる。 */
    internal class ReloadAttempts {
        private val attempted = mutableSetOf<String>()

        fun reserve(key: String, state: VectorSafetyState, force: Boolean): Boolean {
            if (!VectorSafetyGate.allowRequest(state, force, key in attempted)) return false
            attempted.add(key)
            return true
        }

        fun failed(key: String) {
            attempted.remove(key)
        }
    }

    private val attempts = ReloadAttempts()
    @Volatile private var currentService: XposedService? = null
    @Volatile private var screen: Screen? = null
    private class Screen(val context: Context, val listener: Listener)

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    currentService = service
                    triggerAutoHotReloadIfStale()
                }

                override fun onServiceDied(service: XposedService) {
                    if (currentService !== service) return
                    currentService = null
                    triggerAutoHotReloadIfStale()
                }
            },
        )
    }

    fun attach(context: Context, listener: Listener) {
        screen = Screen(context.applicationContext, listener)
        triggerAutoHotReloadIfStale()
    }

    fun detach(listener: Listener) {
        if (screen?.listener === listener) screen = null
    }

    private fun snapshot(service: XposedService?): Snapshot? {
        service ?: return null
        return Snapshot(
            framework = runCatching { service.frameworkName }.getOrNull() ?: return null,
            version = runCatching { service.frameworkVersion }.getOrNull() ?: return null,
            api = runCatching { service.apiVersion }.getOrNull() ?: return null,
            scope = runCatching { service.scope }.getOrNull().orEmpty(),
            targets = runCatching { service.runningTargets }.getOrNull(),
            preferences = runCatching { service.getRemotePreferences(TweaksConfig.PREFS_GROUP).all }.getOrNull(),
        )
    }

    /** 新しい要求で無効になるのは再描画だけ。保存結果は要求元が接続中なら必ず返す。 */
    internal class Request(
        private val attached: () -> Boolean,
        private val sameService: () -> Boolean,
        private val latest: () -> Boolean,
        private val finishAfterDetach: Boolean,
        private val complete: ((Boolean) -> Unit)?,
    ) {
        fun active() = attached() && sameService() && latest()

        fun canEdit() = complete != null && sameService() && (attached() || finishAfterDetach)

        fun deliver(success: Boolean, render: () -> Unit = {}) {
            try {
                if (active()) render()
            } finally {
                if (attached()) complete?.invoke(success)
            }
        }
    }

    fun triggerAutoHotReloadIfStale(force: Boolean = false) = inspect(force, null, null)

    fun edit(
        action: (SharedPreferences) -> Unit,
        finishAfterDetach: Boolean = false,
        complete: (Boolean) -> Unit,
    ) = inspect(false, action, complete, finishAfterDetach)

    private fun inspect(
        force: Boolean,
        action: ((SharedPreferences) -> Unit)?,
        complete: ((Boolean) -> Unit)?,
        finishAfterDetach: Boolean = false,
    ) {
        // APK 置換や接続通知だけでは root を起動せず、次の画面表示で改めて確認する。
        val owner = screen
        if (owner == null) {
            if (complete != null) mainHandler.post { complete(false) }
            return
        }
        val service = currentService
        val id = generation.incrementAndGet()
        val request = Request(
            attached = { screen === owner },
            sameService = { currentService === service },
            latest = { generation.get() == id },
            finishAfterDetach = finishAfterDetach,
            complete = complete,
        )
        fun skipRequest(): Boolean {
            if (request.active() || request.canEdit()) return false
            if (complete != null) mainHandler.post { request.deliver(false) }
            return true
        }
        if (force) mainHandler.post { if (request.active()) owner.listener.render(null, null) }
        worker.execute {
            if (skipRequest()) return@execute
            val result = runCatching { VectorDiagnostics.inspect(owner.context, service, deep = force) }
                .getOrElse { VectorDiagnostics.Result(VectorSafetyState.UNKNOWN) }
            if (skipRequest()) return@execute
            // 自動検査で得た正常レポートはホストへの引き継ぎにだけ使う。
            val displayResult = if (!force && result.state == VectorSafetyState.HEALTHY && result.report != null)
                result.copy(report = null) else result
            val before = if (action == null) snapshot(service) else null
            var success = false
            if (service != null && result.state.allowsOperations) {
                if (action != null) {
                    if (request.canEdit()) {
                        success = runCatching {
                            action(service.getRemotePreferences(TweaksConfig.PREFS_GROUP))
                        }.isSuccess
                    }
                } else {
                    val daemonKey = result.report?.daemon?.let { "${it.boot}:${it.pid}:${it.ticks}" } ?: "quick"
                    for (target in before?.targets.orEmpty()) {
                        if (!request.active()) break
                        if (target.processName.substringBefore(':') !in TweaksConfig.scopePackages) continue
                        if (target.state == HookedTarget.State.RELOADING) continue
                        if (target.state != HookedTarget.State.STALE &&
                            target.loadedVersionCode == BuildConfig.VERSION_CODE.toLong()) continue
                        val key = "$daemonKey:${target.pid}:${target.loadedVersionCode}"
                        if (!attempts.reserve(key, result.state, force)) continue
                        runCatching {
                            val extras = Bundle().apply {
                                putString(VectorSafetyGate.KEY, result.report?.encode())
                            }
                            service.hotReloadModule(target, extras) { _, response ->
                                val status = response?.status() ?: HotReloadResult.Status.FAILED
                                Log.i(TweaksConfig.LOG_TAG, "AUTO_HOT_RELOAD pid=${target.pid} status=$status")
                                worker.execute callback@{
                                    if (status != HotReloadResult.Status.SUCCEEDED) attempts.failed(key)
                                    if (!request.active()) return@callback
                                    val updated = snapshot(service)
                                    mainHandler.post { if (request.active()) owner.listener.render(updated, displayResult) }
                                }
                            }
                        }.onFailure {
                            attempts.failed(key)
                            Log.w(TweaksConfig.LOG_TAG, "自動再読込の要求に失敗しました", it)
                        }
                    }
                }
            }
            val updated = if (action != null && request.active()) snapshot(service) else before
            mainHandler.post {
                request.deliver(success) { owner.listener.render(updated, displayResult) }
            }
        }
    }
}
