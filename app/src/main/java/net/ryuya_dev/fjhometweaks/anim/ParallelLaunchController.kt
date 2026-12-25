package net.ryuya_dev.fjhometweaks.anim

import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.config.AnimationParams
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard

private typealias IconFinder = (View, Float, Float) -> Pair<View, Rect>?

private typealias Pilfer = (displayId: Int, cancelOriginal: Boolean) -> Boolean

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
    private val remoteFinishes =
        ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, ArrayBlockingQueue(64)) { task ->
            Thread(task, "FjHomeTweaks-LaunchFinish").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    private val outstanding = AtomicInteger()
    private val epoch = AtomicLong()
    private val starts = AtomicLong()
    private var latestStart = 0L
    @Volatile private var active: Session? = null
    private var switchingLaunch = false
    @Volatile
    var retired = false
        private set

    private var claimedDownTime = -1L
    private var claimedDevice = -1

    fun hasActiveSession() = Looper.myLooper() == main.looper && active != null

    fun isSwitchingLaunch() = Looper.myLooper() == main.looper && switchingLaunch

    fun recordPendingLaunch(view: View, rect: Rect) {
        if (Looper.myLooper() == main.looper) active?.recordPendingLaunch(view, rect)
    }

    // 同期通知が滞留したら新規起動を純正に戻す。既存の終了通知は捨てない。
    fun canAttach() = !retired && outstanding.get() < 2

    fun suspendSessions() {
        epoch.incrementAndGet()
        val cleanup = Runnable {
            claimedDownTime = -1L
            claimedDevice = -1
            try {
                active?.finishUnmodified()
            } finally {
                if (retired) remoteFinishes.shutdown()
            }
        }
        if (Looper.myLooper() == main.looper) cleanup.run()
        else if (!main.postAtFrontOfQueue(cleanup) && retired) remoteFinishes.shutdown()
    }

    fun retire() {
        retired = true
        try {
            suspendSessions()
        } finally {
            deadlines.shutdownNow()
        }
    }

    fun createRunner(
        view: View,
        iconRect: Rect,
        health: RuntimeHealthGuard,
        iconFinder: IconFinder,
        paramsProvider: () -> AnimationParams = { AnimationParams.DEFAULT },
    ): IRecentsAnimationRunner = Runner(view, Rect(iconRect), health, iconFinder, paramsProvider)

    fun ownsRunner(runner: IRecentsAnimationRunner) = runner is Runner && !runner.expired

    private class Runner(
        view: View,
        val icon: Rect,
        private val health: RuntimeHealthGuard,
        val iconFinder: IconFinder,
        val paramsProvider: () -> AnimationParams,
    ) : IRecentsAnimationRunner.Stub() {
        private val createdAt = epoch.get()
        val expired get() = health.bypass || retired || createdAt != epoch.get()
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
            if (expired) completion.finish(null)
            else completion.arm(scrubbing = false, commit = null)
            main.postAtFrontOfQueue {
                val surfaces = HashSet<SurfaceControl>()
                collectLaunchSurfaces(surfaces, apps)
                collectLaunchSurfaces(surfaces, wallpapers)
                runCatching { info?.releaseAllSurfaces() }
                val opening =
                    apps?.singleOrNull { it.mode == RemoteAnimationTarget.MODE_OPENING }
                        ?.let(AppTarget::opening)
                val view = source.get()
                if (
                    completion.closed ||
                        expired ||
                        sequence < latestStart ||
                        view == null ||
                        opening == null
                ) {
                    surfaces.forEach { runCatching { it.release() } }
                    completion.finish(null)
                    return@postAtFrontOfQueue
                }
                latestStart = sequence
                active?.let { it.finish(it.animator.target >= 0.5f) }
                val closing =
                    apps.firstOrNull {
                        it.mode == RemoteAnimationTarget.MODE_CLOSING &&
                            it.leash?.isValid == true && targetKind(it) == TaskKind.HOME
                    }
                runCatching {
                        val session = Session(this, view, completion, opening, closing, surfaces)
                        active = session
                        log { "PARALLEL_LAUNCH_START task=${opening.taskId}" }
                        session.armWatchdog()
                        session.animator.startOpen()
                    }
                    .onFailure {
                        Log.w(TweaksConfig.LOG_TAG, "並列起動の初期化に失敗しました", it)
                        val session = active?.takeIf { it.completion === completion }
                        if (session != null) session.finish(true)
                        else {
                            surfaces.forEach { surface -> runCatching { surface.release() } }
                            completion.finish(true)
                        }
                    }
            }
        }

        override fun onAnimationCanceled(taskIds: IntArray?, taskSnapshots: Array<TaskSnapshot>?) {
            pending.get()?.close()
            main.post {
                taskSnapshots?.forEach { runCatching { it.hardwareBuffer?.close() } }
                active
                    ?.takeIf { it.runner === this }
                    ?.let {
                        log { "PARALLEL_LAUNCH_CANCEL" }
                        it.cleanup()
                    }
            }
        }

        override fun onTasksAppeared(
            apps: Array<RemoteAnimationTarget>?,
            transitionInfo: TransitionInfo?,
        ) {
            main.post {
                runCatching { transitionInfo?.releaseAllSurfaces() }
                val session = active?.takeIf { it.runner === this }
                val surfaces = session?.surfaces ?: HashSet()
                collectLaunchSurfaces(surfaces, apps)
                if (session == null) surfaces.forEach { runCatching { it.release() } }
                else if (expired) session.finishUnmodified()
                else
                    runCatching { session.appeared(apps.orEmpty()) }
                        .onFailure {
                            Log.w(TweaksConfig.LOG_TAG, "起動先の切り替えに失敗しました", it)
                            session.finish(true)
                        }
            }
        }
    }

    private const val SWITCH_TIMEOUT_MS = 900L

    private data class PendingSwitch(
        val view: View,
        val rect: Rect,
        val requestedAt: Long,
        val dispatched: Boolean,
    )

    private class ExitingTask(
        val target: AppTarget,
        val fromRect: RectF,
        val toIcon: Rect,
        val fromProgress: Float,
        val fromAlpha: Float,
        val fromCorner: Float,
        initialHomeProgress: Float,
        lastFrameTimeNanos: Long,
    ) {
        val motion = ExitMotion(fromProgress, initialHomeProgress, lastFrameTimeNanos)
    }

    private class Session(
        val runner: Runner,
        val view: View,
        val completion: Completion,
        var opening: AppTarget,
        var home: RemoteAnimationTarget?,
        val surfaces: MutableSet<SurfaceControl>,
    ) {
        val displayId = view.display?.displayId ?: 0
        val height =
            max(view.rootView.height, view.resources.displayMetrics.heightPixels).coerceAtLeast(1)
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        val bottomEdge = height - 64f * view.resources.displayMetrics.density
        private val radius =
            view.rootWindowInsets
                ?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                ?.radius
                ?.toFloat() ?: (32f * view.resources.displayMetrics.density)
        var currentView = view
            private set

        private var originalAlpha = view.alpha
        private var originalVisibility = view.visibility
        private var currentIcon = Rect(runner.icon)
        private var overlay: FloatingIconOverlay? = null
        private var needsIcon = true
        private var iconChanged = false
        private var lastOpeningAlpha = 0f
        private val maxShadow = 14f * view.resources.displayMetrics.density
        private val scaledIcon = RectF()
        private val frame = LaunchFrame()
        val lastAppScreenRect
            get() = frame.screenRect

        private val exitFrame = LaunchFrame()
        private val exitingTasks = mutableListOf<ExitingTask>()
        private val choreographer = Choreographer.getInstance()
        private var frameTimeNanos = 0L
        private var exitTickPending = false
        private val exitTick =
            Choreographer.FrameCallback {
                exitTickPending = false
                if (active === this && (animator.scrubbing || animator.atRest)) {
                    frameTimeNanos = it
                    renderSafely(animator.progress, animator.offsetX, animator.offsetY)
                }
            }
        private var pendingSwitch: PendingSwitch? = null
        private val expireSwitch = Runnable {
            pendingSwitch?.let { log { "PARALLEL_LAUNCH_SWITCH_TIMEOUT dispatched=${it.dispatched}" } }
            cancelPendingSwitch()
        }
        private var homeScale = 1f
        private var homeProgress = 0f
        private val watchdog = Runnable { finish(animator.target >= 0.5f) }
        private var params = runner.paramsProvider()
        var animator: SpringProgressAnimator = newAnimator()
            private set

        private fun newAnimator() = SpringProgressAnimator(::renderSafely, ::settled, params = params)

        val gesture = Gesture(this)
        private var cleanedUp = false
        // 他の初期化に失敗してもネイティブ資源を残さないよう、最後に作成する。
        private val transaction = SurfaceControl.Transaction()

        fun armWatchdog() {
            main.removeCallbacks(watchdog)
            val deadline = completion.arm(animator.scrubbing, animator.target >= 0.5f)
            main.postAtTime(watchdog, deadline)
        }

        private fun awaitSwitch(request: PendingSwitch) {
            pendingSwitch = request
            main.removeCallbacks(expireSwitch)
            main.postAtTime(expireSwitch, request.requestedAt + SWITCH_TIMEOUT_MS)
        }

        private fun cancelPendingSwitch() {
            main.removeCallbacks(expireSwitch)
            pendingSwitch = null
            if (animator.atRest) finish(animator.target >= 0.5f)
        }

        fun recordPendingLaunch(source: View, rect: Rect) {
            // 起動オプションが生成されても、待機期限は最初のタップ時刻を基準にする。
            val requestedAt = if (isSwitchingLaunch()) pendingSwitch?.requestedAt else null
            awaitSwitch(
                PendingSwitch(
                    source,
                    Rect(rect),
                    requestedAt ?: SystemClock.uptimeMillis(),
                    dispatched = true,
                )
            )
        }

        fun requestSwitchTo(source: View, rect: Rect) {
            awaitSwitch(
                PendingSwitch(source, Rect(rect), SystemClock.uptimeMillis(), dispatched = false)
            )
            log { "PARALLEL_LAUNCH_SWITCH_TAP view=${source.javaClass.simpleName} rect=$rect" }
            val clicked =
                runCatching {
                        switchingLaunch = true
                        try {
                            source.performClick()
                        } finally {
                            switchingLaunch = false
                        }
                    }
                    .onFailure { Log.w(TweaksConfig.LOG_TAG, "割り込み先の起動に失敗しました", it) }
                    .getOrDefault(false)
            if (!clicked && active === this) cancelPendingSwitch()
        }

        fun hitIcon(x: Float, y: Float): Pair<View, Rect>? {
            // ホームのサーフェスに掛けた縮尺を戻してからビュー座標と照合する。
            val bounds = home?.screenSpaceBounds
            val cx = bounds?.exactCenterX() ?: 0f
            val cy = bounds?.exactCenterY() ?: 0f
            val rawX = cx + (x - cx) / homeScale
            val rawY = cy + (y - cy) / homeScale
            val hit = runner.iconFinder(view.rootView, rawX, rawY)
            if (hit != null) return hit
            // 逆再生の序盤はクロスフェードで起動元自身だけが透明になる。
            return if (
                animator.target < 0.5f &&
                    currentView.isAttachedToWindow &&
                    rawX >= currentIcon.left &&
                    rawX < currentIcon.right &&
                    rawY >= currentIcon.top &&
                    rawY < currentIcon.bottom
            )
                currentView to currentIcon
            else null
        }

        fun refreshExitTick() {
            if (
                !exitTickPending &&
                    exitingTasks.isNotEmpty() &&
                    (animator.scrubbing || animator.atRest)
            ) {
                exitTickPending = true
                choreographer.postFrameCallback(exitTick)
            }
        }

        private fun settled(commit: Boolean) {
            if (pendingSwitch == null) finish(commit)
            else renderSafely(animator.progress, animator.offsetX, animator.offsetY)
        }

        fun appeared(targets: Array<out RemoteAnimationTarget>) {
            log { "PARALLEL_LAUNCH_APPEARED tasks=${targets.joinToString { it.taskId.toString() }}" }
            val nextTarget = targets.singleOrNull { it.mode == RemoteAnimationTarget.MODE_OPENING }
                ?: return finishUnmodified()
            if (nextTarget.leash?.isValid == true && targetKind(nextTarget) == TaskKind.HOME) {
                main.removeCallbacks(expireSwitch)
                pendingSwitch = null
                home = nextTarget
                gesture.reset()
                animator.reverseToHome()
                log { "PARALLEL_LAUNCH_REVERSE" }
                armWatchdog()
                return
            }
            val next = AppTarget.opening(nextTarget) ?: return finishUnmodified()
            if (next.taskId == opening.taskId) return
            val now = SystemClock.uptimeMillis()
            exitingTasks.removeAll { exit ->
                if (exit.target.taskId != next.taskId) false
                else {
                    transaction.hideTask(exit.target)
                    true
                }
            }
            if (opening.leash?.isValid == true) {
                val progress = animator.progress.coerceIn(0f, 1f)
                exitingTasks.add(
                    0,
                    ExitingTask(
                        opening,
                        RectF(lastAppScreenRect),
                        Rect(currentIcon),
                        progress,
                        lastOpeningAlpha,
                        iconCorner(progress),
                        homeProgress,
                        frameTimeNanos,
                    ),
                )
            }
            restoreIcon()
            needsIcon = true
            pendingSwitch
                ?.takeIf { now - it.requestedAt <= SWITCH_TIMEOUT_MS }
                ?.let {
                    currentView = it.view
                    originalAlpha = currentView.alpha
                    originalVisibility = currentView.visibility
                    currentIcon = it.rect
                }
            pendingSwitch = null
            main.removeCallbacks(expireSwitch)
            opening = next
            gesture.reset()
            animator.stop()
            params = runner.paramsProvider()
            animator = newAnimator()
            animator.startOpen()
            if (active === this) armWatchdog()
        }

        private fun renderSafely(progress: Float, x: Float, y: Float) {
            if (active !== this) return
            if (runner.expired) return finishUnmodified()
            runCatching { render(progress, x, y) }
                .onFailure {
                    Log.w(TweaksConfig.LOG_TAG, "描画に失敗したため遷移を終了します", it)
                    finish(animator.target >= 0.5f)
                }
        }

        private fun render(progress: Float, offsetX: Float, offsetY: Float) {
            check(opening.leash?.isValid == true)
            // 物理状態は切り詰めず、描画関数の定義域だけを制限する。
            val p = progress.coerceIn(0f, 1f)
            frameTimeNanos = max(frameTimeNanos, animator.lastFrameTimeNanos)
            val homeTarget = home?.takeIf { it.leash?.isValid == true }
            val anchor = homeTarget?.screenSpaceBounds ?: opening.screenSpaceBounds
            homeProgress = p
            for (index in exitingTasks.indices) {
                homeProgress = max(homeProgress, exitingTasks[index].motion.advance(frameTimeNanos))
            }
            homeScale = if (homeTarget == null) 1f else homeScaleFor(homeProgress, params.openHomeScale)
            scaleRectAboutCenter(currentIcon, anchor, homeScale, scaledIcon)
            frame.open(
                scaledIcon,
                opening.screenSpaceBounds,
                p,
                offsetX,
                offsetY,
                animator.scrubbing,
                params,
            )
            renderExits(anchor)
            val corner = iconCorner(p)
            // アイコンの生成や描画に失敗した場合は、このフレームから代替の透明度を使う。
            ensureOverlay()
            val u = animator.timelineProgress
            val changed = drawIcon(u, corner, anchor)
            val alpha = openingAlpha(u, params)
            transaction.drawTask(
                opening,
                frame,
                corner,
                alpha,
                100,
                shadowRadius(maxShadow, p),
            )
            if (homeTarget != null)
                transaction.drawHome(homeTarget, homeScale, 98 - exitingTasks.size)
            LaunchMethods.commit(
                transaction,
                choreographer,
                if (changed || iconChanged) currentView else null,
            )
            lastOpeningAlpha = alpha
            iconChanged = false
            refreshExitTick()
        }

        private fun ensureOverlay() {
            if (!needsIcon) return
            needsIcon = false
            overlay = FloatingIconOverlay.create(currentView)
        }

        private fun drawIcon(u: Float, corner: Float, anchor: Rect): Boolean {
            val alpha = overlayAlpha(u, params)
            overlay?.let {
                try {
                    return it.draw(
                        u, alpha, params.openIconFadeEnd, frame.screenRect, corner, anchor, homeScale,
                    )
                } catch (error: Throwable) {
                    Log.w(TweaksConfig.LOG_TAG, "純正アイコンを透明度制御に切り替えます", error)
                    restoreIcon()
                }
            }
            if (currentView.alpha == alpha) return false
            currentView.alpha = alpha
            return true
        }

        private fun restoreIcon() {
            iconChanged = overlay != null || currentView.alpha != 1f
            try {
                overlay?.close()
            } finally {
                overlay = null
                currentView.alpha = originalAlpha
                currentView.visibility = originalVisibility
                currentView.invalidate()
            }
        }

        private fun iconCorner(p: Float) =
            lerp(
                minOf(currentIcon.width(), currentIcon.height()).coerceAtLeast(1) *
                    homeScale *
                    0.5f,
                radius,
                p,
            )

        private fun renderExits(anchor: Rect) {
            var index = 0
            while (index < exitingTasks.size) {
                val exit = exitingTasks[index]
                val t = exit.motion.fraction
                if (exit.target.leash?.isValid != true || t >= 1f) {
                    transaction.hideTask(exit.target)
                    exitingTasks.removeAt(index)
                    continue
                }
                val eased = 1f - exit.motion.remaining
                val from = exit.fromRect
                scaleRectAboutCenter(exit.toIcon, anchor, homeScale, scaledIcon)
                exitFrame.screenRect.set(
                    lerp(from.left, scaledIcon.left, eased),
                    lerp(from.top, scaledIcon.top, eased),
                    lerp(from.right, scaledIcon.right, eased),
                    lerp(from.bottom, scaledIcon.bottom, eased),
                )
                val corner =
                    lerp(
                        exit.fromCorner,
                        minOf(scaledIcon.width(), scaledIcon.height()) * 0.5f,
                        eased,
                    )
                transaction.drawTask(
                    exit.target,
                    exitFrame,
                    corner,
                    exitAlpha(exit.fromAlpha, t),
                    99 - index,
                    shadowRadius(maxShadow, exit.fromProgress * exit.motion.remaining),
                )
                index++
            }
        }

        // 引き受け済みの遷移では終了方向を上書きせず、表示順の決定をシステムに戻す。
        fun finishUnmodified() {
            if (active !== this) return
            try {
                if (!completion.closed) {
                    runCatching {
                        transaction.restoreApp(opening)
                        for (exit in exitingTasks) transaction.restoreApp(exit.target)
                        home?.takeIf { it.leash?.isValid == true }?.let { transaction.drawHome(it, 1f, 98) }
                        LaunchMethods.commit(transaction, choreographer, currentView)
                    }.onFailure { Log.w(TweaksConfig.LOG_TAG, "タスクの表示を復元できませんでした", it) }
                }
            } finally {
                try {
                    cleanup()
                } finally {
                    completion.finish(null)
                }
            }
        }

        fun finish(commit: Boolean) {
            if (active !== this) return
            if (completion.closed) {
                cleanup()
                return
            }
            try {
                for (exit in exitingTasks) transaction.hideTask(exit.target)
                exitingTasks.clear()
                if (commit && opening.leash?.isValid == true) {
                    frame.screenRect.set(opening.screenSpaceBounds)
                    transaction.drawTask(opening, frame, radius, 1f, 100, 0f)
                } else {
                    transaction.hideTask(opening)
                }
                home
                    ?.takeIf { it.leash?.isValid == true }
                    ?.let {
                        transaction.drawHome(it, if (commit) homeScaleFor(1f, params.openHomeScale) else 1f, 98)
                    }
                LaunchMethods.commit(transaction, choreographer, null)
            } catch (error: Throwable) {
                Log.w(TweaksConfig.LOG_TAG, "最終フレームを適用できませんでした", error)
            } finally {
                try {
                    cleanup()
                } finally {
                    log { if (commit) "PARALLEL_LAUNCH_FINISH_APP" else "PARALLEL_LAUNCH_FINISH_HOME" }
                    completion.finish(commit)
                }
            }
        }

        fun cleanup() {
            if (cleanedUp) return
            cleanedUp = true
            if (active === this) active = null
            runCatching { main.removeCallbacks(watchdog) }
            runCatching { animator.stop() }
            runCatching { gesture.reset() }
            runCatching { main.removeCallbacks(expireSwitch) }
            runCatching { choreographer.removeFrameCallback(exitTick) }
            exitTickPending = false
            pendingSwitch = null
            exitingTasks.clear()
            runCatching { restoreIcon() }
            runCatching { transaction.close() }
            surfaces.forEach { runCatching { it.release() } }
            surfaces.clear()
        }
    }

    /** 横取り済みの入力列は遷移が先に終了しても指を離すまで消費する。 */
    fun onInputEvent(event: MotionEvent, pilfer: Pilfer): Boolean {
        if (Looper.myLooper() != main.looper) return false
        val session = active
        val claimed = event.downTime == claimedDownTime && event.deviceId == claimedDevice
        if (!hasActiveSession() && !claimed) return false
        val handled =
            session != null &&
                LaunchMethods.displayId(event, session.displayId) == session.displayId &&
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
        private var maxMoveDist = 0f
        private var scrubStartX = 0f
        private var scrubStartY = 0f
        private var anchorProgress = 0f
        private var anchorX = 0f
        private var anchorY = 0f

        fun reset() {
            tracker?.recycle()
            tracker = null
            pointer = -1
        }

        fun handle(event: MotionEvent, pilfer: Pilfer): Boolean {
            val animator = session.animator
            val distance = session.height * 0.45f
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                reset()
                pointer = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                maxMoveDist = 0f
                tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                return downY >= session.bottomEdge
            }
            val velocity = tracker ?: return false
            velocity.addMovement(event)
            val passedDown = downY < session.bottomEdge
            val index = event.findPointerIndex(pointer)
            if (index < 0) return animator.scrubbing
            val x = event.getRawX(index)
            val y = event.getRawY(index)
            val dx = x - downX
            val dy = y - downY
            maxMoveDist = max(maxMoveDist, hypot(dx, dy))
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (!animator.scrubbing) {
                        val threshold =
                            if (passedDown) session.slop.toFloat() else session.slop * 0.5f
                        if (-dy <= threshold || -dy <= abs(dx)) {
                            if (passedDown && (dy > session.slop || abs(dx) > session.slop)) reset()
                            return false
                        }
                        if (
                            !runCatching { pilfer(session.displayId, passedDown) }
                                .getOrDefault(false)
                        ) {
                            reset()
                            return false
                        }
                        animator.beginScrub()
                        anchorProgress = animator.progress
                        anchorX = animator.offsetX
                        anchorY = animator.offsetY
                        scrubStartX = x
                        scrubStartY = y
                        session.refreshExitTick()
                        session.armWatchdog()
                        log { "PARALLEL_LAUNCH_SCRUB_BEGIN" }
                    } else {
                        animator.updateScrub(
                            anchorProgress + (y - scrubStartY) / distance,
                            anchorX + (x - scrubStartX) * 0.35f,
                            anchorY + (y - scrubStartY) * 0.15f,
                        )
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxMoveDist = Float.POSITIVE_INFINITY
                    return animator.scrubbing
                }
                MotionEvent.ACTION_POINTER_UP ->
                    if (event.getPointerId(event.actionIndex) != pointer) return animator.scrubbing
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> Unit
                else -> return animator.scrubbing
            }
            var consumed = animator.scrubbing
            if (consumed) {
                velocity.computeCurrentVelocity(1000)
                val speed = velocity.getYVelocity(pointer)
                animator.endScrub(speed / distance, speed)
                if (animator.target < 0.5f) log { "PARALLEL_LAUNCH_REVERSE" }
                session.armWatchdog()
            } else if (
                event.actionMasked == MotionEvent.ACTION_UP &&
                    maxMoveDist <= session.slop &&
                    (animator.target < 0.5f || !session.lastAppScreenRect.contains(downX, downY))
            ) {
                val hit =
                    runCatching { session.hitIcon(downX, downY) }
                        .onFailure { Log.w(TweaksConfig.LOG_TAG, "割り込み元のアイコンを取得できませんでした", it) }
                        .getOrNull()
                if (
                    hit != null &&
                        (hit.first !== session.currentView || animator.target < 0.5f) &&
                        runCatching { pilfer(session.displayId, passedDown) }.getOrDefault(false)
                ) {
                    consumed = true
                    if (hit.first === session.currentView) {
                        animator.resumeOpen()
                        log { "PARALLEL_LAUNCH_RESUME_OPEN" }
                        session.armWatchdog()
                    } else session.requestSwitchTo(hit.first, hit.second)
                }
            }
            reset()
            return consumed
        }
    }

    /** 入力・描画スレッドが停止しても Binder の終了通知を一度だけ送る。 */
    private class Completion(private val controller: IRecentsAnimationController) {
        private var timer: ScheduledFuture<*>? = null
        private var generation = 0
        @Volatile
        var closed = false
            private set

        @Synchronized
        fun arm(scrubbing: Boolean, commit: Boolean?): Long {
            val deadline = SystemClock.uptimeMillis() + if (scrubbing) 10_000L else 5_000L
            if (closed) return deadline
            timer?.cancel(false)
            val current = ++generation
            timer = try {
                deadlines.schedule(
                    {
                        synchronized(this) {
                            if (closed || current != generation) return@schedule
                            finish(commit)
                        }
                        log {
                            if (commit == true) "PARALLEL_LAUNCH_FINISH_APP timeout"
                            else "PARALLEL_LAUNCH_FINISH_HOME timeout"
                        }
                        main.postAtFrontOfQueue {
                            active?.takeIf { it.completion === this }?.cleanup()
                        }
                    },
                    (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L) + 16L,
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: RejectedExecutionException) {
                finish(null)
                null
            }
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

        @Synchronized
        fun finish(commit: Boolean?) {
            if (close()) finishRemote(controller, commit)
        }
    }

    private fun finishRemote(controller: IRecentsAnimationController, commit: Boolean?) {
        outstanding.incrementAndGet()
        val notification = Runnable {
            try {
                if (commit != null)
                    runCatching { controller.setWillFinishToHome(commit) }
                        .onFailure { Log.w(TweaksConfig.LOG_TAG, "終了方向を設定できませんでした", it) }
                runCatching { controller.finish(false, false, null) }
                    .onFailure { Log.w(TweaksConfig.LOG_TAG, "遷移の終了通知に失敗しました", it) }
            } finally {
                outstanding.decrementAndGet()
            }
        }
        try {
            remoteFinishes.execute(notification)
        } catch (_: RejectedExecutionException) {
            // 退役と競合した遅着通知も、終了待ちのまま残さない。
            notification.run()
        }
    }

    private inline fun log(message: () -> String) {
        if (BuildConfig.DEBUG) Log.i(TweaksConfig.LOG_TAG, message())
    }
}
