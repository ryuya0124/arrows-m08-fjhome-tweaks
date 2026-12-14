package net.ryuya_dev.fjhometweaks.anim

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.RemoteAnimationTarget
import android.view.RoundedCorner
import android.view.SurfaceControl
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.window.IRecentsAnimationController
import android.window.IRecentsAnimationRunner
import android.window.TaskSnapshot
import android.window.TransitionInfo
import java.lang.ref.WeakReference
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/** Binder 側は引数を引き渡すだけにし、描画・入力・所有権の変更はメインスレッドで直列化する。 */
internal object ParallelLaunchController {
    private val main = Handler(Looper.getMainLooper())
    private val deadlines =
        ScheduledThreadPoolExecutor(1) { work ->
                Thread(work, "FjHomeTweaks-LaunchTimeout").apply { isDaemon = true }
            }
            .apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(10, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
    private val starts = AtomicLong()
    private var latestStart = 0L
    private var active: Session? = null
    @Volatile
    var retired = false
        private set

    private var claimedDownTime = -1L
    private var claimedDevice = -1

    private val cornerMethod =
        runCatching {
                SurfaceControl.Transaction::class
                    .java
                    .getMethod(
                        "setCornerRadius",
                        SurfaceControl::class.java,
                        Float::class.javaPrimitiveType,
                    )
            }
            .getOrNull()
    private val matrixMethod =
        runCatching {
                val scalar = Float::class.javaPrimitiveType
                SurfaceControl.Transaction::class
                    .java
                    .getMethod(
                        "setMatrix",
                        SurfaceControl::class.java,
                        scalar,
                        scalar,
                        scalar,
                        scalar,
                    )
            }
            .getOrNull()
    private val displayMethod =
        runCatching { MotionEvent::class.java.getMethod("getDisplayId") }.getOrNull()

    fun hasActiveSession() = active != null

    fun retire() {
        retired = true
        val cleanup = Runnable {
            active?.let { it.finish(it.animator.target >= 0.5f) }
            claimedDownTime = -1L
        }
        if (Looper.myLooper() == main.looper) cleanup.run() else main.postAtFrontOfQueue(cleanup)
    }

    fun createRunner(view: View, iconRect: Rect): IRecentsAnimationRunner =
        Runner(view, Rect(iconRect))

    private class Runner(view: View, val icon: Rect) : IRecentsAnimationRunner.Stub() {
        val source = WeakReference(view)
        @Volatile private var pending = WeakReference<Completion>(null)

        override fun onAnimationStart(
            controller: IRecentsAnimationController,
            apps: Array<RemoteAnimationTarget>?,
            wallpapers: Array<RemoteAnimationTarget>?,
            homeContentInsets: Rect?,
            minimizedHomeBounds: Rect?,
            extras: Bundle?,
            info: TransitionInfo?,
        ) {
            val sequence = starts.incrementAndGet()
            val completion = Completion(controller)
            pending = WeakReference(completion)
            completion.arm(scrubbing = false, commit = true)
            main.postAtFrontOfQueue {
                val surfaces = HashSet<SurfaceControl>()
                collect(surfaces, apps)
                collect(surfaces, wallpapers)
                info?.releaseAllSurfaces()
                val opening =
                    apps?.firstOrNull {
                        it.mode == RemoteAnimationTarget.MODE_OPENING && it.leash.isValid
                    }
                val view = source.get()
                if (
                    completion.closed ||
                        retired ||
                        sequence < latestStart ||
                        view == null ||
                        opening == null
                ) {
                    surfaces.forEach { it.release() }
                    completion.finish(if (opening == null) null else true)
                    return@postAtFrontOfQueue
                }
                latestStart = sequence
                active?.let { it.finish(it.animator.target >= 0.5f) }
                val closing =
                    apps.firstOrNull { it.mode == RemoteAnimationTarget.MODE_CLOSING && isHome(it) }
                        ?: apps.firstOrNull { it.mode == RemoteAnimationTarget.MODE_CLOSING }
                runCatching {
                        val session = Session(this, view, completion, opening, closing, surfaces)
                        active = session
                        log("PARALLEL_LAUNCH_START task=${opening.taskId}")
                        session.armWatchdog()
                        session.animator.startOpen()
                    }
                    .onFailure {
                        Log.w(TweaksConfig.LOG_TAG, "並列起動の初期化に失敗しました", it)
                        val session = active
                        if (session != null) session.finish(true)
                        else {
                            surfaces.forEach { surface -> surface.release() }
                            completion.finish(true)
                        }
                    }
            }
        }

        override fun onAnimationCanceled(taskIds: IntArray?, taskSnapshots: Array<TaskSnapshot>?) {
            pending.get()?.close()
            main.post {
                taskSnapshots?.forEach { it.hardwareBuffer?.close() }
                active
                    ?.takeIf { it.runner === this }
                    ?.let {
                        log("PARALLEL_LAUNCH_CANCEL")
                        it.cleanup()
                    }
            }
        }

        override fun onTasksAppeared(
            apps: Array<RemoteAnimationTarget>?,
            transitionInfo: TransitionInfo?,
        ) {
            main.post {
                transitionInfo?.releaseAllSurfaces()
                val session = active?.takeIf { it.runner === this }
                val surfaces = session?.surfaces ?: HashSet()
                collect(surfaces, apps)
                if (session == null) surfaces.forEach { it.release() }
                else
                    runCatching { session.appeared(apps.orEmpty()) }
                        .onFailure {
                            Log.w(TweaksConfig.LOG_TAG, "起動先の切り替えに失敗しました", it)
                            session.finish(true)
                        }
            }
        }
    }

    private fun collect(
        surfaces: MutableSet<SurfaceControl>,
        targets: Array<RemoteAnimationTarget>?,
    ) {
        targets?.forEach {
            surfaces.add(it.leash)
            it.startLeash?.let(surfaces::add)
        }
    }

    private fun isHome(target: RemoteAnimationTarget): Boolean {
        val task = target.taskInfo ?: return false
        return task.baseActivity?.packageName == TweaksConfig.TARGET_PACKAGE ||
            task.baseIntent?.hasCategory(Intent.CATEGORY_HOME) == true
    }

    private class Session(
        val runner: Runner,
        val view: View,
        val completion: Completion,
        var opening: RemoteAnimationTarget,
        var home: RemoteAnimationTarget?,
        val surfaces: MutableSet<SurfaceControl>,
    ) {
        val displayId = view.display?.displayId ?: 0
        val height =
            max(view.rootView.height, view.resources.displayMetrics.heightPixels).coerceAtLeast(1)
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        val bottomEdge = height - 160f * view.resources.displayMetrics.density
        private val radius =
            view.rootWindowInsets
                ?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                ?.radius
                ?.toFloat() ?: (32f * view.resources.displayMetrics.density)
        private val transaction = SurfaceControl.Transaction()
        private val crop = Rect()
        private val watchdog = Runnable { finish(animator.target >= 0.5f) }
        val animator: SpringProgressAnimator = SpringProgressAnimator(::renderSafely, ::finish)
        val gesture = Gesture(this)

        fun armWatchdog() {
            main.removeCallbacks(watchdog)
            val deadline = completion.arm(animator.scrubbing, animator.target >= 0.5f)
            main.postAtTime(watchdog, deadline)
        }

        fun appeared(targets: Array<out RemoteAnimationTarget>) {
            log("PARALLEL_LAUNCH_APPEARED tasks=${targets.joinToString { it.taskId.toString() }}")
            val nextHome =
                targets.firstOrNull {
                    it.mode == RemoteAnimationTarget.MODE_OPENING &&
                        (it.taskId == home?.taskId || isHome(it))
                }
            if (nextHome != null) {
                home = nextHome
                gesture.reset()
                animator.reverseToHome()
                log("PARALLEL_LAUNCH_REVERSE")
                armWatchdog()
                return
            }
            val next =
                targets.firstOrNull {
                    it.mode == RemoteAnimationTarget.MODE_OPENING &&
                        it.taskId != opening.taskId &&
                        it.leash.isValid
                } ?: return
            if (opening.leash.isValid) transaction.setAlpha(opening.leash, 0f)
            opening = next
            gesture.reset()
            animator.startOpen()
            if (active === this) armWatchdog()
        }

        private fun renderSafely(progress: Float, x: Float, y: Float) {
            runCatching { render(progress, x, y) }
                .onFailure {
                    Log.w(TweaksConfig.LOG_TAG, "描画に失敗したため遷移を終了します", it)
                    finish(animator.target >= 0.5f)
                }
        }

        private fun render(p: Float, offsetX: Float, offsetY: Float) {
            val app = opening.leash
            check(app.isValid)
            val bounds = opening.screenSpaceBounds
            val width = bounds.width().coerceAtLeast(1)
            val height = bounds.height().coerceAtLeast(1)
            val icon = runner.icon
            val drawnWidth = lerp(icon.width().toFloat(), width.toFloat(), p)
            val drawnHeight = lerp(icon.height().toFloat(), height.toFloat(), p)
            val scale = max(drawnWidth / width, drawnHeight / height)
            val centerX = lerp(icon.exactCenterX(), bounds.exactCenterX(), p) + offsetX
            val centerY = lerp(icon.exactCenterY(), bounds.exactCenterY(), p) + offsetY
            val insetX = ((width - drawnWidth / scale) * 0.5f).roundToInt().coerceAtLeast(0)
            val insetY = ((height - drawnHeight / scale) * 0.5f).roundToInt().coerceAtLeast(0)
            crop.set(insetX, insetY, width - insetX, height - insetY)
            setScale(app, scale)
            val rootOffsetX =
                bounds.left - (opening.localBounds?.left ?: opening.position?.x ?: bounds.left)
            val rootOffsetY =
                bounds.top - (opening.localBounds?.top ?: opening.position?.y ?: bounds.top)
            transaction
                .setPosition(
                    app,
                    centerX - width * scale / 2f - rootOffsetX,
                    centerY - height * scale / 2f - rootOffsetY,
                )
                .setCrop(app, crop)
                .setAlpha(app, (p / 0.14f).coerceIn(0f, 1f))
                .setVisibility(app, true)
                .setLayer(app, 100)
            val corner = lerp(minOf(icon.width(), icon.height()) / 2f, radius, p)
            cornerMethod?.invoke(transaction, app, corner / scale)
            home
                ?.takeIf { it.leash.isValid }
                ?.let {
                    val homeScale = lerp(1f, 0.94f, p)
                    setScale(it.leash, homeScale)
                    transaction
                        .setPosition(
                            it.leash,
                            it.screenSpaceBounds.width() * (1f - homeScale) / 2f,
                            it.screenSpaceBounds.height() * (1f - homeScale) / 2f,
                        )
                        .setVisibility(it.leash, true)
                        .setLayer(it.leash, 99)
                        .setAlpha(it.leash, 1f)
                }
            transaction.apply()
            view.alpha = 1f - (p / 0.14f).coerceIn(0f, 1f)
        }

        private fun setScale(leash: SurfaceControl, scale: Float) {
            if (matrixMethod != null) matrixMethod.invoke(transaction, leash, scale, 0f, 0f, scale)
            else transaction.setScale(leash, scale, scale)
        }

        fun finish(commit: Boolean) {
            if (active !== this) return
            if (completion.closed) {
                cleanup()
                return
            }
            try {
                if (commit) render(1f, 0f, 0f)
                else {
                    if (opening.leash.isValid) transaction.setAlpha(opening.leash, 0f)
                    home
                        ?.leash
                        ?.takeIf { it.isValid }
                        ?.let {
                            setScale(it, 1f)
                            transaction
                                .setPosition(it, 0f, 0f)
                                .setVisibility(it, true)
                                .setAlpha(it, 1f)
                        }
                    transaction.apply()
                }
            } catch (error: Exception) {
                Log.w(TweaksConfig.LOG_TAG, "最終フレームを適用できませんでした", error)
            } finally {
                try {
                    cleanup()
                } finally {
                    log(if (commit) "PARALLEL_LAUNCH_FINISH_APP" else "PARALLEL_LAUNCH_FINISH_HOME")
                    completion.finish(commit)
                }
            }
        }

        fun cleanup() {
            active = null
            main.removeCallbacks(watchdog)
            animator.stop()
            gesture.reset()
            view.alpha = 1f
            transaction.close()
            surfaces.forEach { it.release() }
            surfaces.clear()
        }
    }

    /** 横取り済みの入力列は遷移が先に終了しても指を離すまで消費する。 */
    fun onInputEvent(event: MotionEvent, pilfer: (Int) -> Boolean): Boolean {
        if (Looper.myLooper() != main.looper) return false
        val session = active
        val claimed = event.downTime == claimedDownTime && event.deviceId == claimedDevice
        if (!hasActiveSession() && !claimed) return false
        val displayId =
            runCatching { displayMethod?.invoke(event) as? Int }.getOrNull() ?: session?.displayId
        val handled =
            session != null &&
                displayId == session.displayId &&
                session.gesture.handle(event, pilfer)
        if (handled) {
            claimedDownTime = event.downTime
            claimedDevice = event.deviceId
        }
        if (
            (claimed || handled) &&
                (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL)
        ) {
            claimedDownTime = -1L
        }
        return handled || claimed
    }

    private class Gesture(private val session: Session) {
        private var tracker: VelocityTracker? = null
        private var pointer = -1
        private var downX = 0f
        private var downY = 0f
        private var anchorProgress = 0f
        private var anchorX = 0f
        private var anchorY = 0f

        fun reset() {
            tracker?.recycle()
            tracker = null
            pointer = -1
        }

        fun handle(event: MotionEvent, pilfer: (Int) -> Boolean): Boolean {
            val animator = session.animator
            val distance = session.height * 0.45f
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                reset()
                pointer = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                tracker = VelocityTracker.obtain()
            }
            val velocity = tracker ?: return false
            velocity.addMovement(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val index = event.findPointerIndex(pointer)
                    if (index < 0) return animator.scrubbing
                    val dx = event.getRawX(index) - downX
                    val dy = event.getRawY(index) - downY
                    if (!animator.scrubbing) {
                        if (-dy <= session.slop || -dy <= abs(dx)) {
                            if (
                                downY < session.bottomEdge &&
                                    (dy > session.slop || abs(dx) > session.slop)
                            )
                                reset()
                            return false
                        }
                        if (!runCatching { pilfer(session.displayId) }.getOrDefault(false)) {
                            reset()
                            return false
                        }
                        animator.beginScrub()
                        anchorProgress = animator.progress
                        anchorX = animator.offsetX
                        anchorY = animator.offsetY
                        downX = event.getRawX(index)
                        downY = event.getRawY(index)
                        session.armWatchdog()
                        log("PARALLEL_LAUNCH_SCRUB_BEGIN")
                    } else {
                        animator.updateScrub(
                            anchorProgress + dy / distance,
                            anchorX + dx * 0.35f,
                            anchorY + dy * 0.15f,
                        )
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP ->
                    if (event.getPointerId(event.actionIndex) != pointer) return animator.scrubbing
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> Unit
                else -> return animator.scrubbing
            }
            val consumed = animator.scrubbing
            if (consumed) {
                velocity.computeCurrentVelocity(1000)
                val speed = velocity.getYVelocity(pointer)
                animator.endScrub(speed / distance, speed)
                if (animator.target < 0.5f) log("PARALLEL_LAUNCH_REVERSE")
                session.armWatchdog()
            }
            reset()
            return consumed
        }
    }

    /** 入力・描画スレッドが停止しても Binder の終了通知を一度だけ送る。 */
    private class Completion(private val controller: IRecentsAnimationController) {
        private val startedAt = SystemClock.uptimeMillis()
        private var timer: ScheduledFuture<*>? = null
        private var generation = 0
        @Volatile
        var closed = false
            private set

        @Synchronized
        fun arm(scrubbing: Boolean, commit: Boolean): Long {
            val deadline = startedAt + if (scrubbing) 10_000L else 5_000L
            if (closed) return deadline
            timer?.cancel(false)
            val current = ++generation
            timer =
                deadlines.schedule(
                    {
                        synchronized(this) {
                            if (closed || current != generation) return@schedule
                            finish(commit)
                        }
                        log(
                            if (commit) "PARALLEL_LAUNCH_FINISH_APP timeout"
                            else "PARALLEL_LAUNCH_FINISH_HOME timeout"
                        )
                        main.postAtFrontOfQueue {
                            active?.takeIf { it.completion === this }?.cleanup()
                        }
                    },
                    (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L) + 16L,
                    TimeUnit.MILLISECONDS,
                )
            // 通常はメイン側で最終フレームを描画し、停止している場合だけ独立タイマーが引き取る。
            return deadline
        }

        @Synchronized
        fun close(): Boolean {
            if (closed) return false
            closed = true
            timer?.cancel(false)
            timer = null
            return true
        }

        fun finish(commit: Boolean?) {
            if (close()) finishRemote(controller, commit)
        }
    }

    private fun finishRemote(controller: IRecentsAnimationController, commit: Boolean?) {
        ForkJoinPool.commonPool().execute {
            if (commit != null)
                runCatching { controller.setWillFinishToHome(commit) }
                    .onFailure { Log.w(TweaksConfig.LOG_TAG, "終了方向を設定できませんでした", it) }
            runCatching { controller.finish(false, false, null) }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "遷移の終了通知に失敗しました", it) }
        }
    }

    private fun lerp(from: Float, to: Float, p: Float) = from + (to - from) * p

    private fun log(message: String) {
        Log.i(TweaksConfig.LOG_TAG, message)
    }
}
