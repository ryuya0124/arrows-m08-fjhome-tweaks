package net.ryuya_dev.fjhometweaks.anim

import android.content.Intent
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
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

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
    private val starts = AtomicLong()
    private var latestStart = 0L
    private var active: Session? = null
    private var switchingLaunch = false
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

    fun isSwitchingLaunch() = Looper.myLooper() == main.looper && switchingLaunch

    fun recordPendingLaunch(view: View, rect: Rect) {
        active?.recordPendingLaunch(view, rect)
    }

    fun retire() {
        retired = true
        val cleanup = Runnable { active?.let { it.finish(it.animator.target >= 0.5f) } }
        if (Looper.myLooper() == main.looper) cleanup.run() else main.postAtFrontOfQueue(cleanup)
    }

    fun createRunner(view: View, iconRect: Rect, iconFinder: IconFinder): IRecentsAnimationRunner =
        Runner(view, Rect(iconRect), iconFinder)

    private class Runner(view: View, val icon: Rect, val iconFinder: IconFinder) :
        IRecentsAnimationRunner.Stub() {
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

    private const val EXIT_DURATION_MS = 280L
    private const val SWITCH_TIMEOUT_MS = 900L

    private data class PendingSwitch(
        val view: View,
        val rect: Rect,
        val requestedAt: Long,
        val dispatched: Boolean,
    )

    private data class ExitingTask(
        val target: RemoteAnimationTarget,
        val fromRect: RectF,
        val toIcon: Rect,
        val startTimeMs: Long,
        val fromCorner: Float,
    )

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
        val bottomEdge = height - 64f * view.resources.displayMetrics.density
        private val radius =
            view.rootWindowInsets
                ?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                ?.radius
                ?.toFloat() ?: (32f * view.resources.displayMetrics.density)
        private val transaction = SurfaceControl.Transaction()
        var currentView = view
            private set

        private var currentIcon = Rect(runner.icon)
        private val frame = LaunchFrame()
        val lastAppScreenRect
            get() = frame.screenRect

        private val exitFrame = LaunchFrame()
        private val exitingTasks = mutableListOf<ExitingTask>()
        private val choreographer = Choreographer.getInstance()
        private var exitTickPending = false
        private val exitTick =
            Choreographer.FrameCallback {
                exitTickPending = false
                if (active === this && (animator.scrubbing || animator.atRest)) {
                    renderSafely(animator.progress, animator.offsetX, animator.offsetY)
                }
            }
        private var pendingSwitch: PendingSwitch? = null
        private val expireSwitch = Runnable {
            pendingSwitch?.let { log("PARALLEL_LAUNCH_SWITCH_TIMEOUT dispatched=${it.dispatched}") }
            cancelPendingSwitch()
        }
        private var homeScale = 1f
        private val watchdog = Runnable { finish(animator.target >= 0.5f) }
        val animator: SpringProgressAnimator = SpringProgressAnimator(::renderSafely, ::settled)
        val gesture = Gesture(this)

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
            log("PARALLEL_LAUNCH_SWITCH_TAP view=${source.javaClass.simpleName} rect=$rect")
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
                    currentView.alpha == 0f &&
                    currentView.isShown &&
                    RectF(currentIcon).contains(rawX, rawY)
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
            log("PARALLEL_LAUNCH_APPEARED tasks=${targets.joinToString { it.taskId.toString() }}")
            val nextHome =
                targets.firstOrNull {
                    it.mode == RemoteAnimationTarget.MODE_OPENING &&
                        (it.taskId == home?.taskId || isHome(it))
                }
            if (nextHome != null) {
                main.removeCallbacks(expireSwitch)
                pendingSwitch = null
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
            val now = SystemClock.uptimeMillis()
            exitingTasks.removeAll { exit ->
                if (exit.target.taskId != next.taskId) false
                else {
                    if (exit.target.leash.isValid)
                        transaction.setVisibility(exit.target.leash, false)
                    true
                }
            }
            if (opening.leash.isValid) {
                exitingTasks +=
                    ExitingTask(
                        opening,
                        RectF(lastAppScreenRect),
                        Rect(currentIcon),
                        now,
                        iconCorner(animator.progress),
                    )
            }
            currentView.alpha = 1f
            pendingSwitch
                ?.takeIf { now - it.requestedAt <= SWITCH_TIMEOUT_MS }
                ?.let {
                    currentView = it.view
                    currentIcon = it.rect
                }
            pendingSwitch = null
            main.removeCallbacks(expireSwitch)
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
            check(opening.leash.isValid)
            frame.open(
                currentIcon,
                opening.screenSpaceBounds,
                p,
                offsetX,
                offsetY,
                animator.scrubbing,
            )
            renderExits()
            drawTask(opening, frame, iconCorner(p), smoothstep(0.01f, 0.14f, p), 100)
            homeScale = 1f
            home
                ?.takeIf { it.leash.isValid }
                ?.let {
                    homeScale = lerp(1f, 0.94f, p)
                    setScale(it.leash, homeScale)
                    transaction
                        .setPosition(
                            it.leash,
                            it.screenSpaceBounds.width() * (1f - homeScale) / 2f,
                            it.screenSpaceBounds.height() * (1f - homeScale) / 2f,
                        )
                        .setVisibility(it.leash, true)
                        .setLayer(it.leash, 98)
                        .setAlpha(it.leash, 1f)
                }
            transaction.apply()
            currentView.alpha = 1f - smoothstep(0f, 0.14f, p)
            refreshExitTick()
        }

        private fun iconCorner(p: Float) =
            lerp(
                minOf(currentIcon.width(), currentIcon.height()).coerceAtLeast(1) * 0.5f,
                radius,
                p,
            )

        private fun drawTask(
            target: RemoteAnimationTarget,
            geometry: LaunchFrame,
            corner: Float,
            alpha: Float,
            layer: Int,
        ) {
            val bounds = target.screenSpaceBounds
            val rootX =
                bounds.left - (target.localBounds?.left ?: target.position?.x ?: bounds.left)
            val rootY = bounds.top - (target.localBounds?.top ?: target.position?.y ?: bounds.top)
            geometry.mapToSurface(bounds, rootX, rootY)
            val leash = target.leash
            setScale(leash, geometry.scale)
            transaction
                .setPosition(leash, geometry.posX, geometry.posY)
                .setCrop(leash, geometry.crop)
                .setAlpha(leash, alpha)
                .setVisibility(leash, true)
                .setLayer(leash, layer)
            cornerMethod?.invoke(transaction, leash, corner / geometry.scale)
        }

        private fun renderExits() {
            if (exitingTasks.isEmpty()) return
            val now = SystemClock.uptimeMillis()
            val iterator = exitingTasks.iterator()
            while (iterator.hasNext()) {
                val exit = iterator.next()
                val leash = exit.target.leash
                val t = ((now - exit.startTimeMs).toFloat() / EXIT_DURATION_MS).coerceIn(0f, 1f)
                if (!leash.isValid || t >= 1f) {
                    if (leash.isValid) transaction.setAlpha(leash, 0f).setVisibility(leash, false)
                    iterator.remove()
                    continue
                }
                val eased = 1f - (1f - t) * (1f - t)
                val from = exit.fromRect
                val to = exit.toIcon
                exitFrame.screenRect.set(
                    lerp(from.left, to.left.toFloat(), eased),
                    lerp(from.top, to.top.toFloat(), eased),
                    lerp(from.right, to.right.toFloat(), eased),
                    lerp(from.bottom, to.bottom.toFloat(), eased),
                )
                val corner = lerp(exit.fromCorner, minOf(to.width(), to.height()) * 0.5f, eased)
                drawTask(exit.target, exitFrame, corner, 1f - eased, 99)
            }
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
                for (exit in exitingTasks) {
                    val leash = exit.target.leash
                    if (leash.isValid) transaction.setAlpha(leash, 0f).setVisibility(leash, false)
                }
                exitingTasks.clear()
                if (commit) render(1f, 0f, 0f)
                else {
                    if (opening.leash.isValid)
                        transaction.setAlpha(opening.leash, 0f).setVisibility(opening.leash, false)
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
            main.removeCallbacks(expireSwitch)
            choreographer.removeFrameCallback(exitTick)
            pendingSwitch = null
            exitingTasks.clear()
            currentView.alpha = 1f
            transaction.close()
            surfaces.forEach { it.release() }
            surfaces.clear()
        }
    }

    /** 横取り済みの入力列は遷移が先に終了しても指を離すまで消費する。 */
    fun onInputEvent(event: MotionEvent, pilfer: Pilfer): Boolean {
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
                        log("PARALLEL_LAUNCH_SCRUB_BEGIN")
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
                if (animator.target < 0.5f) log("PARALLEL_LAUNCH_REVERSE")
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
                        log("PARALLEL_LAUNCH_RESUME_OPEN")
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
        fun arm(scrubbing: Boolean, commit: Boolean): Long {
            val deadline = SystemClock.uptimeMillis() + if (scrubbing) 10_000L else 5_000L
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

        @Synchronized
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

    private fun log(message: String) {
        Log.i(TweaksConfig.LOG_TAG, message)
    }
}
