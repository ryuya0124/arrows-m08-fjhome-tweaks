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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "FjHomeTweaks-Vector") }
    private val generation = AtomicLong()
    private val services = Services<XposedService>()
    @Volatile private var screen: Screen? = null
    private class Screen(val id: Long, val context: Context, val listener: Listener)

    /** サービス死亡通知と別世代の接続が並行しても、古い通知では新しい接続を消さない。 */
    internal class Services<T : Any> {
        private val sequence = AtomicLong()
        private val active = AtomicReference<Connection<T>?>()
        val current get() = active.get()

        fun bind(service: T): Connection<T>? = active.getAndSet(Connection(sequence.incrementAndGet(), service))

        fun disconnect(service: T): Connection<T>? {
            val previous = current ?: return null
            if (previous.service !== service || !active.compareAndSet(previous, null)) return null
            return previous
        }
    }

    /** 接続世代内の可変状態はすべて直列ワーカーで扱う。 */
    internal class Connection<T : Any>(val id: Long, val service: T) {
        val persistence = VectorDiagnostics.Persistence()
        val attempts = ReloadAttempts()
        var remote: SharedPreferences? = null
        var settings: ConfirmedSettings? = null
        var snapshot: Snapshot? = null
    }

    /** 失敗した編集を含み得る共有マップは初回だけ読み、以降は成功した差分だけ反映する。 */
    internal class ConfirmedSettings(private val prefs: SharedPreferences) {
        var values: Map<String, *> = prefs.all.toMap()
            private set

        fun save(changes: Map<String, Any?>): Boolean = runCatching {
            val editor = prefs.edit()
            val next = values.toMutableMap()
            for ((key, value) in changes) {
                when (value) {
                    null -> editor.remove(key)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    else -> error("未対応の設定値です")
                }
                if (value == null) next.remove(key) else next[key] = value
            }
            if (!editor.commit()) return false
            values = next
            true
        }.getOrDefault(false)
    }

    internal data class Ticket(val requestId: Long, val pid: Int, val serviceId: Long)
    internal data class Pending(val key: String, val screenId: Long, val result: VectorDiagnostics.Result)

    /** 強制更新でも応答待ちの同じ要求は重複させない。期限切れ後の応答は無視する。 */
    internal class ReloadAttempts {
        private val attempted = mutableSetOf<String>()
        private val pending = mutableMapOf<Ticket, Pending>()

        fun reserve(key: String, state: VectorSafetyState, force: Boolean): Boolean {
            if (!VectorSafetyGate.allowRequest(state, force, key in attempted)) return false
            attempted.add(key)
            return true
        }

        fun track(ticket: Ticket, request: Pending, force: Boolean): Boolean {
            if (ticket in pending || pending.values.any { it.key == request.key }) return false
            if (!reserve(request.key, request.result.state, force)) return false
            pending[ticket] = request
            return true
        }

        fun failed(key: String) {
            attempted.remove(key)
        }

        fun finish(ticket: Ticket, success: Boolean): Pending? {
            val request = pending.remove(ticket) ?: return null
            if (!success) failed(request.key)
            return request
        }

        fun disconnect() {
            pending.clear()
            attempted.clear()
        }
    }

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    connectionChanged(services.bind(service))
                }

                override fun onServiceDied(service: XposedService) {
                    connectionChanged(services.disconnect(service) ?: return)
                }
            },
        )
    }

    private fun connectionChanged(previous: Connection<XposedService>?) {
        if (previous != null) worker.execute { previous.attempts.disconnect() }
        mainHandler.post { triggerAutoHotReloadIfStale() }
    }

    fun attach(context: Context, listener: Listener) {
        screen = Screen(generation.incrementAndGet(), context.applicationContext, listener)
        triggerAutoHotReloadIfStale()
    }

    fun detach(listener: Listener) {
        if (screen?.listener === listener) screen = null
    }

    private fun snapshot(connection: Connection<XposedService>, refreshTargets: Boolean, force: Boolean = false): Snapshot? {
        val service = connection.service
        val cached = connection.snapshot
        val metadata = if (cached != null && !force) cached else Snapshot(
            framework = runCatching { service.frameworkName }.getOrNull() ?: return null,
            version = runCatching { service.frameworkVersion }.getOrNull() ?: return null,
            api = runCatching { service.apiVersion }.getOrNull() ?: return null,
            scope = runCatching { service.scope }.getOrNull().orEmpty(),
            targets = null,
            preferences = null,
        )
        val targets = if (refreshTargets) runCatching { service.runningTargets }.getOrNull() else metadata.targets
        return metadata.copy(targets = targets, preferences = connection.settings?.values)
            .also { connection.snapshot = it }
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
                if (attached()) complete?.invoke(success && sameService())
            }
        }
    }

    fun triggerAutoHotReloadIfStale(force: Boolean = false) = inspect(force)

    fun edit(
        changes: (Map<String, *>) -> Map<String, Any?>,
        afterCommit: () -> Boolean = { true },
        finishAfterDetach: Boolean = true,
        complete: (Boolean) -> Unit,
    ) = inspect(false, changes, afterCommit, finishAfterDetach, complete)

    private fun inspect(
        force: Boolean,
        changes: ((Map<String, *>) -> Map<String, Any?>)? = null,
        afterCommit: () -> Boolean = { true },
        finishAfterDetach: Boolean = false,
        complete: ((Boolean) -> Unit)? = null,
    ) {
        // APK 置換や接続通知だけでは root を起動せず、次の画面表示で改めて確認する。
        val owner = screen
        if (owner == null) {
            if (complete != null) mainHandler.post { complete(false) }
            return
        }
        val screenId = owner.id
        val app = owner.context
        val connection = services.current
        val id = generation.incrementAndGet()
        val request = Request(
            attached = { screen?.id == screenId },
            sameService = { services.current === connection },
            latest = { generation.get() == id },
            finishAfterDetach = finishAfterDetach,
            complete = complete,
        )
        fun skipRequest(): Boolean {
            if (request.active() || request.canEdit()) return false
            if (complete != null) mainHandler.post { request.deliver(false) }
            return true
        }
        if (force) mainHandler.post { if (request.active()) screen?.listener?.render(null, null) }
        worker.execute {
            if (skipRequest()) return@execute
            val remote = connection?.let {
                it.remote ?: runCatching { it.service.getRemotePreferences(TweaksConfig.PREFS_GROUP) }
                    .getOrNull()?.also { prefs -> it.remote = prefs }
            }
            val result = runCatching { VectorDiagnostics.inspect(app, remote, connection?.persistence, deep = force) }
                .getOrElse { VectorDiagnostics.Result(VectorSafetyState.UNKNOWN) }
            if (skipRequest()) return@execute
            val displayResult = if (!force && result.state == VectorSafetyState.HEALTHY && result.report != null)
                result.copy(report = null) else result
            var success = false
            val updated = connection?.let {
                if (it.settings == null && remote != null) {
                    it.settings = runCatching { ConfirmedSettings(remote) }.getOrNull()
                }
                val settings = it.settings
                if (changes != null && settings != null && request.canEdit() && result.state.allowsOperations) {
                    success = runCatching { settings.save(changes(settings.values)) && afterCommit() }.getOrDefault(false)
                }
                snapshot(it, refreshTargets = changes == null, force = force)
            }
            if (changes == null && connection != null && result.state.allowsOperations) {
                val daemonKey = result.report?.daemon?.let { "${it.boot}:${it.pid}:${it.ticks}" } ?: "quick"
                for (target in updated?.targets.orEmpty()) {
                    if (!request.active()) break
                    if (target.processName.substringBefore(':') !in TweaksConfig.scopePackages) continue
                    if (target.state == HookedTarget.State.RELOADING) continue
                    if (target.state != HookedTarget.State.STALE &&
                        target.loadedVersionCode == BuildConfig.VERSION_CODE.toLong()) continue
                    val ticket = Ticket(id, target.pid, connection.id)
                    val pending = Pending("$daemonKey:${target.pid}:${target.loadedVersionCode}", screenId, displayResult)
                    if (!connection.attempts.track(ticket, pending, force)) continue
                    runCatching {
                        val extras = Bundle().apply { putString(VectorSafetyGate.KEY, result.report?.encode()) }
                        connection.service.hotReloadModule(target, extras, ReloadCallback(ticket))
                        scheduleTimeout(ticket)
                    }.onFailure {
                        connection.attempts.finish(ticket, false)
                        Log.w(TweaksConfig.LOG_TAG, "自動再読込の要求に失敗しました", it)
                    }
                }
            }
            mainHandler.post {
                request.deliver(success) { screen?.listener?.render(updated, displayResult) }
            }
        }
    }

    /** 応答が失われてサービス内部に残っても、画面・リスナー・サービス本体は捕捉しない。 */
    internal class ReloadCallback(private val ticket: Ticket) : XposedService.HotReloadCallback {
        override fun onHotReloadResult(target: HookedTarget, result: HotReloadResult) {
            val success = result.status() == HotReloadResult.Status.SUCCEEDED
            worker.execute { completeReload(ticket, success) }
        }
    }

    private fun scheduleTimeout(ticket: Ticket) {
        worker.schedule({ completeReload(ticket, false) }, 15L, TimeUnit.SECONDS)
    }

    private fun completeReload(ticket: Ticket, success: Boolean) {
        val connection = services.current?.takeIf { it.id == ticket.serviceId } ?: return
        val pending = connection.attempts.finish(ticket, success) ?: return
        fun active() = services.current === connection && generation.get() == ticket.requestId &&
            screen?.id == pending.screenId
        if (!active()) return
        val updated = snapshot(connection, refreshTargets = true)
        mainHandler.post { if (active()) screen?.listener?.render(updated, pending.result) }
    }
}
