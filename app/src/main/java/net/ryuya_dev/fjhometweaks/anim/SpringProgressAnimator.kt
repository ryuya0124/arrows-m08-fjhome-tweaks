package net.ryuya_dev.fjhometweaks.anim

import android.os.SystemClock
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import net.ryuya_dev.fjhometweaks.config.AnimationParams

/** 区間の初期状態から直接解く。途中のフレーム数や丸め誤差を次の位置に持ち越さない。 */
internal class SpringMotion(stiffness: Double, dampingRatio: Double) {
    private val decay = dampingRatio * sqrt(stiffness)
    private val frequency = sqrt(stiffness * abs(1.0 - dampingRatio * dampingRatio))
    private val underdamped = dampingRatio < 1.0
    private val slowRoot = -stiffness / (decay + frequency)
    private var displacement = 0.0
    private var initialSpeed = 0.0
    private var destination = 0.0
    var position = 0f
        private set

    var velocity = 0f
        private set

    fun reset(value: Float, speed: Float, target: Float = 0f) {
        destination = target.toDouble()
        displacement = value.toDouble() - destination
        initialSpeed = speed.toDouble()
        position = value
        velocity = speed
    }

    fun sample(seconds: Double) {
        if (displacement == 0.0 && initialSpeed == 0.0) return
        val x: Double
        val v: Double
        val slope = initialSpeed + decay * displacement
        when {
            frequency == 0.0 -> {
                val envelope = exp(-decay * seconds)
                x = envelope * (displacement + slope * seconds)
                v = envelope * slope - decay * x
            }
            underdamped -> {
                val envelope = exp(-decay * seconds)
                val angle = frequency * seconds
                val c = cos(angle)
                val s = sin(angle)
                x = envelope * (displacement * c + slope * s / frequency)
                v = envelope * (slope * c - displacement * frequency * s) - decay * x
            }
            else -> {
                // 過減衰では双曲線関数のオーバーフローを避け、負の実根を個別に評価する。
                val fastRoot = -decay - frequency
                val fastWeight = (slowRoot * displacement - initialSpeed) / (2.0 * frequency)
                val slow = (displacement - fastWeight) * exp(slowRoot * seconds)
                val fast = fastWeight * exp(fastRoot * seconds)
                x = slow + fast
                v = slowRoot * slow + fastRoot * fast
            }
        }
        position = (destination + x).toFloat()
        velocity = v.toFloat()
    }
}

/** 起動進捗と指に追従する位置を同じフレーム時刻で積分する。メインスレッド専用。 */
internal class SpringProgressAnimator(
    private val render: Renderer,
    private val settled: (Boolean) -> Unit,
    private val frames: Frames = MainFrames,
    private val params: AnimationParams = AnimationParams.DEFAULT,
) : Choreographer.FrameCallback {
    fun interface Renderer {
        fun draw(progress: Float, x: Float, y: Float)
    }

    interface Frames {
        fun uptimeMillis(): Long

        fun post(callback: Choreographer.FrameCallback)

        fun remove(callback: Choreographer.FrameCallback)
    }

    private object MainFrames : Frames {
        private val choreographer = Choreographer.getInstance()

        override fun uptimeMillis() = SystemClock.uptimeMillis()

        override fun post(callback: Choreographer.FrameCallback) =
            choreographer.postFrameCallback(callback)

        override fun remove(callback: Choreographer.FrameCallback) =
            choreographer.removeFrameCallback(callback)
    }

    private val openCurve = CubicBezierCurve(
        params.openBezierX1, params.openBezierY1, params.openBezierX2, params.openBezierY2,
    )
    private val durationSeconds = params.openDurationMs / 1000.0
    private var playingCurve = false
    var timelineProgress = 0f
        private set

    // 通常起動中も位置と瞬間速度を記録し、割り込み時はここからバネを開始する。
    private val motion = SpringMotion(360.0, 0.925)
    private val horizontal = SpringMotion(460.0, 0.96)
    private val vertical = SpringMotion(460.0, 0.96)
    val progress
        get() = motion.position

    val offsetX
        get() = horizontal.position

    val offsetY
        get() = vertical.position

    var target = 1f
        private set

    var scrubbing = false
        private set

    var lastFrameTimeNanos = 0L
        private set

    private var firstFrame = -1L
    private var lastScrub = 0L
    private var running = false
    private var distance = 1f
    val atRest
        get() = !running && !scrubbing

    fun startOpen() {
        motion.reset(0f, (openCurve.slope(0f) / durationSeconds).toFloat())
        timelineProgress = 0f
        horizontal.reset(0f, 0f)
        vertical.reset(0f, 0f)
        animateTo(1f)
        playingCurve = true
        render.draw(progress, offsetX, offsetY)
    }

    fun beginScrub() {
        stop()
        scrubbing = true
        timelineProgress = openCurve.inverse(progress)
        lastScrub = frames.uptimeMillis()
    }

    fun updateScrub(value: Float, x: Float, y: Float) {
        if (!scrubbing || !value.isFinite() || !x.isFinite() || !y.isFinite()) return
        val now = frames.uptimeMillis()
        val dt = (now - lastScrub).coerceAtLeast(1L) / 1000f
        horizontal.reset(x, ((x - offsetX) / dt).coerceIn(-4000f, 4000f))
        vertical.reset(y, ((y - offsetY) / dt).coerceIn(-4000f, 4000f))
        motion.reset(value.coerceIn(0f, 1f), 0f)
        timelineProgress = openCurve.inverse(progress)
        lastScrub = now
        render.draw(progress, x, y)
    }

    fun endScrub(velocityProgressPerSec: Float, velocityYPxPerSec: Float) {
        if (!scrubbing) return
        val progressSpeed = velocityProgressPerSec.takeIf { it.isFinite() } ?: 0f
        val verticalSpeed = velocityYPxPerSec.takeIf { it.isFinite() } ?: 0f
        val toHome = verticalSpeed < -600f || progressSpeed < -1.2f || progress < 0.55f
        // フリックの向きはそのまま使い、残距離に比例して初速を抑える。
        val speed =
            if (toHome) (progressSpeed * 0.10f).coerceIn(-0.4f, 0.2f) * progress
            else (progressSpeed * 0.5f).coerceIn(-0.5f, 2f) * (1f - progress)
        animateTo(if (toHome) 0f else 1f, speed)
    }

    fun reverseToHome() = animateTo(0f)

    fun resumeOpen() = animateTo(1f)

    fun stop() {
        playingCurve = false
        running = false
        scrubbing = false
        frames.remove(this)
    }

    private fun animateTo(destination: Float, speed: Float = motion.velocity) {
        stop()
        target = destination
        distance = abs(progress - target).coerceIn(0.25f, 1f)
        motion.reset(progress, speed, target)
        horizontal.reset(offsetX, horizontal.velocity)
        vertical.reset(offsetY, vertical.velocity)
        firstFrame = -1L
        running = true
        frames.post(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        if (firstFrame < 0L) firstFrame = frameTimeNanos
        lastFrameTimeNanos = frameTimeNanos
        val elapsedNanos = (frameTimeNanos - firstFrame).coerceAtLeast(0L)
        val seconds = elapsedNanos * 1e-9 + 1.0 / 120.0
        val reachedTarget = if (playingCurve) {
            val u = (seconds / durationSeconds).coerceIn(0.0, 1.0).toFloat()
            timelineProgress = u
            openCurve.sampleAndSlope(u) { position, slope ->
                motion.reset(position, (slope / durationSeconds).toFloat(), target)
            }
            u >= 1f
        } else {
            motion.sample(seconds)
            timelineProgress = openCurve.inverse(progress.coerceIn(0f, 1f))
            abs(progress - target) < 0.0025f * distance && abs(motion.velocity) < 0.05f * distance
        }
        horizontal.sample(seconds)
        vertical.sample(seconds)

        if (
            reachedTarget &&
                abs(offsetX) < 0.5f &&
                abs(offsetY) < 0.5f &&
                abs(horizontal.velocity) < 5f &&
                abs(vertical.velocity) < 5f
        ) {
            stop()
            motion.reset(target, 0f, target)
            timelineProgress = target
            horizontal.reset(0f, 0f)
            vertical.reset(0f, 0f)
            settled(target >= 0.5f)
        } else {
            render.draw(progress, offsetX, offsetY)
            if (running) frames.post(this)
        }
    }
}
