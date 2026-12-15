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
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/** ホームへ閉じる純正アニメーションと並行して、新しく現れたアプリだけを描画する。 */
internal object ConcurrentCloseOpenController {
    private const val WATCHDOG_MS = 4000L
    private val main = Handler(Looper.getMainLooper())
    private val state = ConcurrentCloseOpenState<Icon, Session>()

    private class Icon(val view: View, val rect: Rect)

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
        createNativeAnimator: (View, RemoteAnimationTarget) -> Animator?,
        finishToApp: () -> Unit,
    ): Boolean {
        if (Looper.myLooper() != main.looper) return false
        val previous = state.active
        val opening =
            targets.firstOrNull {
                it.mode == RemoteAnimationTarget.MODE_OPENING &&
                    it.leash?.isValid == true &&
                    state.acceptsTask(
                        it.taskId,
                        closingTaskId,
                        previous?.openingId,
                    ) &&
                    !isHome(it)
            } ?: return false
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
            val animator = runCatching { createNativeAnimator(session.icon.view, opening) }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "純正の起動アニメーターを生成できませんでした", it) }
                .getOrNull()
            session.collectSurfaces(targets, opening, animator != null)
            safely("遷移情報のサーフェスを解放できませんでした") { transitionInfo?.releaseAllSurfaces() }
            session.playback.start(
                animator?.let { NativeTask(it, leash) },
                onStart = { layer, reversed, previousFraction ->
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
            state.onHandlerEnded(handler) {
                Log.i(TweaksConfig.LOG_TAG, "CONCURRENT_CLOSE_OPEN_ABORTED task=${it.openingId}")
                it.cleanup()
            }
        }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    fun retire() {
        val end = Runnable { state.retire(Session::finish) }
        if (Looper.myLooper() == main.looper) end.run() else main.postAtFrontOfQueue(end)
    }

    private inline fun safely(message: String, action: () -> Unit) {
        runCatching(action).onFailure { Log.w(TweaksConfig.LOG_TAG, message, it) }
    }

    private class NativeTask(
        private val animator: Animator,
        private val leash: SurfaceControl,
    ) : ConcurrentOpeningAnimation {
        private val transaction = SurfaceControl.Transaction()
        private var closed = false

        private fun closeTransaction() {
            if (closed) return
            closed = true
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
                    animation.removeListener(this)
                    try {
                        ended(cancelled)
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
                    val mapped = reverseOpenFraction(it.animatedValue as Float, startFraction)
                    child.setCurrentFraction(mapped)
                }
                driver.addListener(object : AnimatorListenerAdapter() {
                    private var driverCancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        driverCancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        animation.removeListener(this)
                        driver.removeAllUpdateListeners()
                        if (reverseDriver === animation) reverseDriver = null
                        if (!driverCancelled) {
                            // 純正の終了処理がサーフェスを解放する前にタスクを非表示にする。
                            hide()
                            this@NativeTask.cancel()
                        }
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
            safely("逆再生用のアニメーターを取り消せませんでした") { driver.cancel() }
        }

        override fun hide() = safely("退出タスクを非表示にできませんでした") {
            if (!closed && leash.isValid) {
                transaction.setAlpha(leash, 0f).setVisibility(leash, false).apply()
            }
        }

        override fun end() {
            stopReverseDriver()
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
                Log.i(TweaksConfig.LOG_TAG, "CONCURRENT_CLOSE_OPEN_FINISH task=$openingId")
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
