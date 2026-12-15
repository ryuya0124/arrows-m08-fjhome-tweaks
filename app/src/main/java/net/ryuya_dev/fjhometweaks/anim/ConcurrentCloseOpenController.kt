package net.ryuya_dev.fjhometweaks.anim

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.RemoteAnimationTarget
import android.view.RoundedCorner
import android.view.SurfaceControl
import android.view.View
import android.window.TransitionInfo
import java.lang.ref.WeakReference
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/** ホームへ閉じる純正アニメーションと並行して、新しく現れたアプリだけを描画する。 */
internal object ConcurrentCloseOpenController {
    private const val EXIT_DURATION_MS = 280L
    private const val WATCHDOG_MS = 4000L
    private val main = Handler(Looper.getMainLooper())
    private val state = ConcurrentCloseOpenState<Icon, Session>()

    private class Icon(val view: View, val rect: Rect) {
        val windowRadius =
            view.rootWindowInsets
                ?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                ?.radius
                ?.toFloat() ?: 32f * view.resources.displayMetrics.density
    }

    fun recordPendingLaunch(view: View, iconRect: Rect) {
        if (Looper.myLooper() != main.looper) return
        val source = WeakReference(view)
        val rect = Rect(iconRect)
        state.record(SystemClock.uptimeMillis()) {
            source.get()?.takeUnless { rect.isEmpty }?.let { Icon(it, rect) }
        }
    }

    fun hasActiveSession() = Looper.myLooper() == main.looper && state.hasActiveSession()

    fun noteClosingIconTouchDown() {
        if (Looper.myLooper() == main.looper) state.noteClosingIconTouchDown(SystemClock.uptimeMillis())
    }

    fun shouldBypassResumedCheck() =
        Looper.myLooper() == main.looper && state.shouldBypassResumedCheck(SystemClock.uptimeMillis())

    fun isTracking(handler: Any) = Looper.myLooper() == main.looper && state.isTracking(handler)

    fun tryHandleTasksAppeared(
        handler: Any,
        closingTaskId: Int,
        targets: Array<RemoteAnimationTarget>,
        transitionInfo: TransitionInfo?,
        finishToApp: () -> Unit,
    ): Boolean {
        if (Looper.myLooper() != main.looper) return false
        val previous = state.active
        val opening =
            targets.firstOrNull {
                it.mode == RemoteAnimationTarget.MODE_OPENING &&
                    it.leash.isValid &&
                    state.acceptsTask(
                        it.taskId,
                        closingTaskId,
                        previous?.tasks?.opening?.target?.taskId,
                    ) &&
                    !isHome(it)
            } ?: return false
        val now = SystemClock.uptimeMillis()
        val session =
            state.claim(
                handler,
                now,
                start = { Session(Task(opening, it), finishToApp) },
                switch = { active, icon ->
                    val old = active.tasks.opening
                    old.exitStarted = now
                    old.icon.view.alpha = 1f
                    active.tasks.switchTo(Task(opening, icon ?: old.icon))
                },
            ) ?: return false

        // ここから先は純正へ引数を戻さず、描画に失敗しても終了通知を一度だけ送る。
        runCatching {
                collectLaunchSurfaces(session.surfaces, targets)
                transitionInfo?.releaseAllSurfaces()
                val rect = session.tasks.opening.icon.rect
                Log.i(
                    TweaksConfig.LOG_TAG,
                    if (previous == null)
                        "CONCURRENT_CLOSE_OPEN_START task=${opening.taskId} closingTask=$closingTaskId rect=$rect"
                    else "CONCURRENT_CLOSE_OPEN_SWITCH task=${opening.taskId} rect=$rect",
                )
                if (previous == null) main.postDelayed(session.watchdog, WATCHDOG_MS)
                session.animator.startOpen()
            }
            .onFailure {
                Log.w(TweaksConfig.LOG_TAG, "同時起動を開始できなかったため遷移を終了します", it)
                session.finish()
            }
        return true
    }

    fun onHandlerEnded(handler: Any) {
        val end = Runnable { state.onHandlerEnded(handler, Session::cleanup) }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    fun retire() {
        val end = Runnable { state.retire(Session::finish) }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    private class Task(val target: RemoteAnimationTarget, val icon: Icon) {
        var progress = 0f
        var exitStarted = 0L
    }

    private class Session(first: Task, val finishToApp: () -> Unit) {
        val tasks = ConcurrentOpenTasks(first)
        val surfaces = mutableSetOf<SurfaceControl>()
        private val frame = LaunchFrame()
        val watchdog = Runnable { finish() }
        val animator =
            SpringProgressAnimator(
                render = { p, _, _ ->
                    runCatching { render(p) }
                        .onFailure {
                            Log.w(TweaksConfig.LOG_TAG, "同時起動の描画に失敗しました", it)
                            finish()
                        }
                },
                settled = { finish() },
            )
        private val transaction = SurfaceControl.Transaction()

        private fun draw(task: Task, p: Float, alpha: Float, layer: Int) {
            val rect = task.icon.rect
            frame.open(rect, task.target.screenSpaceBounds, p, 0f, 0f, false)
            val corner = lerp(minOf(rect.width(), rect.height()) * 0.5f, task.icon.windowRadius, p)
            transaction.drawTask(task.target, frame, corner, alpha, layer)
        }

        private fun render(p: Float, finishing: Boolean = false) {
            val now = SystemClock.uptimeMillis()
            val opening = tasks.opening
            val exits = tasks.exitingTasks.iterator()
            while (exits.hasNext()) {
                val old = exits.next()
                val leash = old.target.leash
                val elapsed = (now - old.exitStarted).toFloat() / EXIT_DURATION_MS
                if (
                    !leash.isValid ||
                        finishing ||
                        elapsed >= 1f ||
                        old.target.taskId == opening.target.taskId
                ) {
                    if (leash.isValid) transaction.setAlpha(leash, 0f).setVisibility(leash, false)
                    exits.remove()
                } else {
                    val remaining = (1f - elapsed) * (1f - elapsed)
                    draw(
                        old,
                        old.progress * remaining,
                        smoothstep(0.01f, 0.14f, old.progress) * remaining,
                        999,
                    )
                }
            }
            if (opening.target.leash.isValid) {
                draw(opening, p, smoothstep(0.01f, 0.14f, p), 1000)
            } else if (!finishing) {
                error("開くタスクのサーフェスが無効になりました")
            }
            transaction.apply()
            opening.progress = p
            opening.icon.view.alpha = 1f - smoothstep(0f, 0.14f, p)
        }

        fun finish() {
            if (!state.detach(this)) return
            try {
                runCatching { render(1f, finishing = true) }
                    .onFailure { Log.w(TweaksConfig.LOG_TAG, "同時起動の最終描画に失敗しました", it) }
            } finally {
                try {
                    cleanup()
                } finally {
                    Log.i(
                        TweaksConfig.LOG_TAG,
                        "CONCURRENT_CLOSE_OPEN_FINISH task=${tasks.opening.target.taskId}",
                    )
                    finishToApp()
                }
            }
        }

        fun cleanup() {
            main.removeCallbacks(watchdog)
            runCatching { animator.stop() }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "バネを停止できませんでした", it) }
            runCatching { tasks.opening.icon.view.alpha = 1f }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "アイコンの表示を復元できませんでした", it) }
            tasks.exitingTasks.clear()
            runCatching { transaction.close() }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "描画トランザクションを閉じられませんでした", it) }
            for (surface in surfaces) {
                runCatching { surface.release() }
                    .onFailure { Log.w(TweaksConfig.LOG_TAG, "サーフェスを解放できませんでした", it) }
            }
            surfaces.clear()
        }
    }
}
