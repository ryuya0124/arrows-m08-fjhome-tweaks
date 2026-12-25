package net.ryuya_dev.fjhometweaks.anim

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.RemoteAnimationTarget
import android.view.SurfaceControl
import android.view.View
import android.view.animation.LinearInterpolator
import android.window.TransitionInfo
import java.lang.ref.WeakReference
import java.util.Locale
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/** ホームへ閉じる純正アニメーションと並行して、新しく現れたアプリだけを描画する。 */
internal object ConcurrentCloseOpenController {
    private const val WATCHDOG_MS = 4000L
    private val main = Handler(Looper.getMainLooper())
    private val state = ConcurrentCloseOpenState<Icon, Session>()

    private class Icon(val view: View, val rect: Rect)

    private var gestureHandler = WeakReference<Any>(null)

    fun beginGesture(handler: Any?) {
        if (Looper.myLooper() != main.looper) return
        gestureHandler.get()?.let(state::discardPending)
        gestureHandler = WeakReference(handler)
    }

    fun invalidateGesture(handler: Any) {
        if (Looper.myLooper() != main.looper) {
            main.postAtFrontOfQueue { invalidateGesture(handler) }
            return
        }
        if (gestureHandler.get() === handler) gestureHandler.clear()
        state.discardPending(handler)
    }

    fun recordPendingLaunch(view: View, iconRect: Rect) {
        if (Looper.myLooper() != main.looper) return
        val handler = gestureHandler.get() ?: return
        val source = WeakReference(view)
        val rect = Rect(iconRect)
        state.record(handler, SystemClock.uptimeMillis()) {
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
        createNativeAnimator: (View, RemoteAnimationTarget) -> Animator?,
        finishToApp: () -> Unit,
    ): Boolean {
        if (Looper.myLooper() != main.looper) return false
        val previous = state.active
        val app = targets.singleOrNull { it.mode == RemoteAnimationTarget.MODE_OPENING }
            ?.let(AppTarget::opening) ?: return false
        val opening = app.target
        if (!state.acceptsTask(opening.taskId, closingTaskId, previous?.openingId)) return false
        val leash = opening.leash ?: return false
        fun showOpening(layer: Int? = null) {
            if (!leash.isValid) return
            SurfaceControl.Transaction().use {
                if (layer != null) it.setLayer(leash, layer)
                it.setAlpha(leash, 1f).setVisibility(leash, true).apply()
            }
        }
        val now = SystemClock.uptimeMillis()
        val session =
            state.claim(
                handler,
                now,
                start = { Session(it, finishToApp) },
                switch = { active, icon -> if (icon != null) active.icon = icon },
            ) ?: return false

        // ここから先は純正へ引数を戻さず、描画に失敗しても終了通知を一度だけ送る。
        session.openingId = opening.taskId
        runCatching {
            main.removeCallbacks(session.watchdog)
            main.postDelayed(session.watchdog, WATCHDOG_MS)
            val source = session.icon.view
            val alpha = source.alpha
            val visibility = source.visibility
            val animator = runCatching { createNativeAnimator(session.icon.view, opening) }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "純正の起動アニメーターを生成できませんでした", it) }
                .getOrNull()
            session.collectSurfaces(targets, opening, animator != null)
            safely("遷移情報のサーフェスを解放できませんでした") { transitionInfo?.releaseAllSurfaces() }
            session.playback.start(
                animator?.let { NativeTask(it, app, source, alpha, visibility, session::finish) },
                onStart = logStart@{ layer, reversed, previousFraction ->
                    if (!BuildConfig.DEBUG) return@logStart
                    val message = when {
                        animator == null ->
                            "CONCURRENT_CLOSE_OPEN_FALLBACK_START task=${opening.taskId} layer=$layer rect=${session.icon.rect}"
                        previous == null ->
                            "CONCURRENT_CLOSE_OPEN_NATIVE_START task=${opening.taskId} closingTask=$closingTaskId layer=$layer"
                        else -> {
                            val fraction = previousFraction?.let { "%.2f".format(Locale.ROOT, it) } ?: "unknown"
                            "CONCURRENT_CLOSE_OPEN_NATIVE_SWITCH task=${opening.taskId} layer=$layer reversedPrev=$reversed prevFraction=$fraction"
                        }
                    }
                    Log.i(TweaksConfig.LOG_TAG, message)
                },
                showFallback = ::showOpening,
            )
        }.onFailure {
            Log.w(TweaksConfig.LOG_TAG, "同時起動を開始できなかったため遷移を終了します", it)
            safely("起動先の表示を復元できませんでした") { showOpening() }
            session.finish()
        }
        return true
    }

    fun onHandlerEnded(handler: Any) {
        val end = Runnable {
            invalidateGesture(handler)
            state.onHandlerEnded(handler) {
                if (BuildConfig.DEBUG) Log.i(TweaksConfig.LOG_TAG, "CONCURRENT_CLOSE_OPEN_ABORTED task=${it.openingId}")
                it.cleanup()
            }
        }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    fun suspendSessions() {
        val end = Runnable {
            gestureHandler.clear()
            state.suspendSessions(Session::finish)
        }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    fun retire() {
        val end = Runnable {
            gestureHandler.clear()
            state.retire(Session::finish)
        }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    private inline fun safely(message: String, action: () -> Unit) {
        runCatching(action).onFailure { Log.w(TweaksConfig.LOG_TAG, message, it) }
    }

    private class NativeTask(
        private val animator: Animator,
        private val app: AppTarget,
        private val source: View,
        private val alpha: Float,
        private val visibility: Int,
        private val finishSession: () -> Unit,
    ) : ConcurrentOpeningAnimation {
        private val leash = app.leash
        private val transaction = SurfaceControl.Transaction()
        private var closed = false

        private fun closeTransaction() {
            if (closed) return
            closed = true
            safely("起動元の表示を復元できませんでした") {
                source.alpha = alpha
                source.visibility = visibility
                source.invalidate()
            }
            safely("描画トランザクションを閉じられませんでした") { transaction.close() }
        }

        private var reverseDriver: ValueAnimator? = null
        private fun findValueAnimator(candidate: Animator): ValueAnimator? = when (candidate) {
            is ValueAnimator -> candidate
            is AnimatorSet -> candidate.childAnimations.firstNotNullOfOrNull(::findValueAnimator)
            else -> null
        }

        private val valueAnimator: ValueAnimator?
            get() = findValueAnimator(animator)

        override val openingFraction: Float?
            get() = valueAnimator?.animatedFraction?.coerceIn(0f, 1f)

        override fun start(layer: Int, ended: (Boolean) -> Unit) {
            val listener = object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    try {
                        animation.removeListener(this)
                        ended(cancelled)
                    } catch (error: Throwable) {
                        terminateAfterFailure(error)
                    } finally {
                        closeTransaction()
                    }
                }
            }
            try {
                animator.addListener(listener)
                // マージ直後のタスクは非表示なので、純正の初回描画までは透明のまま前面に置く。
                transaction.setLayer(leash, layer).setAlpha(leash, 0f).setVisibility(leash, true).apply()
                animator.start()
            } catch (error: Throwable) {
                closeTransaction()
                runCatching { animator.removeListener(listener) }
                throw error
            }
        }

        private fun terminateAfterFailure(error: Throwable) {
            // 初回更新は開始処理内で同期実行されるため、切り替え完了後にセッションを閉じる。
            Log.w(TweaksConfig.LOG_TAG, "アニメーターの更新または終了に失敗しました", error)
            stopReverseDriver()
            main.postAtFrontOfQueue {
                safely("描画失敗後の終了処理に失敗しました") { finishSession() }
            }
        }

        override fun reverse(startFraction: Float): Boolean {
            val child = valueAnimator ?: return false
            if (!animator.isRunning || reverseDriver != null) return false
            return runCatching {
                // 純正の描画先を保持し、切替時の位置から子アニメーターの進行度を直接戻す。
                animator.pause()
                val driver = ValueAnimator.ofFloat(startFraction, 0f)
                driver.duration = reverseOpenDurationMs(startFraction)
                driver.interpolator = LinearInterpolator()
                driver.addUpdateListener {
                    if (closed || reverseDriver !== driver) return@addUpdateListener
                    updateReverseFrame({
                        val mapped = reverseOpenFraction(it.animatedValue as Float, startFraction)
                        child.setCurrentFraction(mapped)
                    }, ::terminateAfterFailure)
                }
                driver.addListener(object : AnimatorListenerAdapter() {
                    private var driverCancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        driverCancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (reverseDriver !== animation) return
                        updateReverseFrame({
                            animation.removeListener(this)
                            driver.removeAllUpdateListeners()
                            reverseDriver = null
                            if (!driverCancelled) {
                                // 純正の終了処理がサーフェスを解放する前にタスクを非表示にする。
                                hide()
                                this@NativeTask.cancel()
                            }
                        }, ::terminateAfterFailure)
                    }
                })
                reverseDriver = driver
                driver.start()
            }.onFailure {
                Log.w(TweaksConfig.LOG_TAG, "純正の起動アニメーターを逆再生できませんでした", it)
                stopReverseDriver()
            }.isSuccess
        }

        private fun stopReverseDriver() {
            val driver = reverseDriver ?: return
            reverseDriver = null
            safely("逆再生用のアニメーターを取り消せませんでした") {
                driver.removeAllUpdateListeners()
                driver.removeAllListeners()
                driver.cancel()
            }
        }

        override fun hide() = safely("退出タスクを非表示にできませんでした") {
            if (!closed && leash.isValid) {
                transaction.setAlpha(leash, 0f).setVisibility(leash, false).apply()
            }
        }

        override fun end() {
            stopReverseDriver()
            safely("起動先のサーフェスを復元できませんでした") {
                if (!closed) {
                    transaction.restoreApp(app)
                    transaction.apply()
                }
            }
            safely("純正の起動アニメーターを完了できませんでした") { animator.end() }
            closeTransaction()
        }

        override fun cancel() {
            stopReverseDriver()
            safely("純正の起動アニメーターを取り消せませんでした") { animator.cancel() }
            closeTransaction()
        }
    }

    private class Session(var icon: Icon, val finishToApp: () -> Unit) {
        var openingId = -1
        val playback = ConcurrentOpeningPlayback(::finish)
        val watchdog = Runnable { finish() }
        private val surfaces = mutableSetOf<SurfaceControl>()
        private val nativeSurfaces = mutableSetOf<SurfaceControl>()

        fun collectSurfaces(
            targets: Array<RemoteAnimationTarget>,
            opening: RemoteAnimationTarget,
            native: Boolean,
        ) {
            if (native) {
                // 純正に渡した参照は、後の通知に剰余ターゲットとして現れても手動解放しない。
                opening.leash?.let(nativeSurfaces::add)
                opening.startLeash?.let(nativeSurfaces::add)
                surfaces.removeAll(nativeSurfaces)
            }
            for (target in targets) {
                target.leash?.let { if (it !in nativeSurfaces) surfaces.add(it) }
                target.startLeash?.let { if (it !in nativeSurfaces) surfaces.add(it) }
            }
        }

        fun finish() {
            if (!state.detach(this)) return
            try {
                cleanup(finishOpening = true)
            } finally {
                if (BuildConfig.DEBUG) Log.i(TweaksConfig.LOG_TAG, "CONCURRENT_CLOSE_OPEN_FINISH task=$openingId")
                finishToApp()
            }
        }

        fun cleanup(finishOpening: Boolean = false) {
            main.removeCallbacks(watchdog)
            try {
                playback.stop(finishOpening)
            } finally {
                for (surface in surfaces) safely("サーフェスを解放できませんでした") { surface.release() }
                surfaces.clear()
                nativeSurfaces.clear()
            }
        }
    }
}
