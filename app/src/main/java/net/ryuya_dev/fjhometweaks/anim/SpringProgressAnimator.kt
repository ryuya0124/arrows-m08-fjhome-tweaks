package net.ryuya_dev.fjhometweaks.anim

import android.os.SystemClock
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.sqrt

/** 起動進捗と指に追従する位置を同じフレーム時刻で積分する。メインスレッド専用。 */
internal class SpringProgressAnimator(
    private val render: (Float, Float, Float) -> Unit,
    private val settled: (Boolean) -> Unit,
    private val frames: Frames = MainFrames,
) : Choreographer.FrameCallback {
    interface Frames {
        fun uptimeMillis(): Long
        fun post(callback: Choreographer.FrameCallback)
        fun remove(callback: Choreographer.FrameCallback)
    }

    private object MainFrames : Frames {
        private val choreographer = Choreographer.getInstance()

        override fun uptimeMillis() = SystemClock.uptimeMillis()
        override fun post(callback: Choreographer.FrameCallback) = choreographer.postFrameCallback(callback)
        override fun remove(callback: Choreographer.FrameCallback) = choreographer.removeFrameCallback(callback)
    }

    var progress = 0f
        private set

    var target = 1f
        private set

    var offsetX = 0f
        private set

    var offsetY = 0f
        private set

    var scrubbing = false
        private set

    private var velocity = 0f
    private var velocityX = 0f
    private var velocityY = 0f
    private var lastFrame = 0L
    private var lastScrub = 0L
    private var running = false

    val atRest
        get() = !running && !scrubbing

    fun startOpen() {
        progress = 0f
        velocity = 0f
        offsetX = 0f
        offsetY = 0f
        velocityX = 0f
        velocityY = 0f
        animateTo(1f)
        render(progress, offsetX, offsetY)
    }

    fun beginScrub() {
        stop()
        scrubbing = true
        lastScrub = frames.uptimeMillis()
    }

    fun updateScrub(value: Float, x: Float, y: Float) {
        if (!scrubbing) return
        val now = frames.uptimeMillis()
        val dt = (now - lastScrub).coerceAtLeast(1L) / 1000f
        velocityX = ((x - offsetX) / dt).coerceIn(-4000f, 4000f)
        velocityY = ((y - offsetY) / dt).coerceIn(-4000f, 4000f)
        progress = value.coerceIn(0f, 1f)
        offsetX = x
        offsetY = y
        lastScrub = now
        render(progress, x, y)
    }

    fun endScrub(velocityProgressPerSec: Float, velocityYPxPerSec: Float) {
        if (!scrubbing) return
        // 行き先は指の速さで決め、バネに引き継ぐ初速だけを抑える。
        val toHome = velocityYPxPerSec < -600f || velocityProgressPerSec < -1.2f || progress < 0.55f
        velocity =
            if (toHome) (velocityProgressPerSec * 0.25f).coerceIn(-0.8f, 0.2f)
            else (velocityProgressPerSec * 0.5f).coerceIn(-0.5f, 2.0f)
        animateTo(if (toHome) 0f else 1f)
    }

    fun reverseToHome() = animateTo(0f)

    fun resumeOpen() = animateTo(1f)

    fun stop() {
        running = false
        scrubbing = false
        frames.remove(this)
    }

    private fun animateTo(destination: Float) {
        stop()
        target = destination
        lastFrame = 0L
        running = true
        frames.post(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt =
            if (lastFrame == 0L) 0.001f
            else ((frameTimeNanos - lastFrame) * 1e-9f).coerceIn(0.001f, 0.032f)
        lastFrame = frameTimeNanos
        velocity += acceleration(progress - target, velocity, PROGRESS_STIFFNESS, PROGRESS_DAMPING) * dt
        velocityX += acceleration(offsetX, velocityX, OFFSET_STIFFNESS, OFFSET_DAMPING) * dt
        velocityY += acceleration(offsetY, velocityY, OFFSET_STIFFNESS, OFFSET_DAMPING) * dt
        progress = (progress + velocity * dt).coerceIn(0f, 1f)
        offsetX += velocityX * dt
        offsetY += velocityY * dt

        if (
            abs(progress - target) < 0.001f &&
                abs(velocity) < 0.02f &&
                abs(offsetX) < 0.5f &&
                abs(offsetY) < 0.5f &&
                abs(velocityX) < 5f &&
                abs(velocityY) < 5f
        ) {
            stop()
            progress = target
            offsetX = 0f
            offsetY = 0f
            settled(target >= 0.5f)
        } else {
            render(progress, offsetX, offsetY)
            if (running) frames.post(this)
        }
    }

    private fun acceleration(displacement: Float, speed: Float, stiffness: Float, damping: Float) =
        -stiffness * displacement - damping * speed

    private companion object {
        const val PROGRESS_STIFFNESS = 340f
        val PROGRESS_DAMPING = 2f * 0.90f * sqrt(PROGRESS_STIFFNESS)
        const val OFFSET_STIFFNESS = 420f
        val OFFSET_DAMPING = 2f * 0.92f * sqrt(OFFSET_STIFFNESS)
    }
}
