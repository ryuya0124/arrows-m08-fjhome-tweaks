package net.ryuya_dev.fjhometweaks.anim

import android.os.SystemClock
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.sqrt

/** 起動進捗と指に追従する位置を同じフレーム時刻で積分する。メインスレッド専用。 */
internal class SpringProgressAnimator(
    private val render: (Float, Float, Float) -> Unit,
    private val settled: (Boolean) -> Unit,
) : Choreographer.FrameCallback {
    private val choreographer = Choreographer.getInstance()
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
        lastScrub = SystemClock.uptimeMillis()
    }

    fun updateScrub(value: Float, x: Float, y: Float) {
        if (!scrubbing) return
        val now = SystemClock.uptimeMillis()
        val dt = (now - lastScrub).coerceAtLeast(1L) / 1000f
        velocityX = (x - offsetX) / dt
        velocityY = (y - offsetY) / dt
        progress = value.coerceIn(0f, 1f)
        offsetX = x
        offsetY = y
        lastScrub = now
        render(progress, x, y)
    }

    fun endScrub(velocityProgressPerSec: Float, velocityYPxPerSec: Float) {
        if (!scrubbing) return
        velocity = velocityProgressPerSec
        val toHome = velocityYPxPerSec < -600f || velocity < -1.2f || progress < 0.55f
        animateTo(if (toHome) 0f else 1f)
    }

    fun reverseToHome() = animateTo(0f)

    fun resumeOpen() = animateTo(1f)

    fun stop() {
        running = false
        scrubbing = false
        choreographer.removeFrameCallback(this)
    }

    private fun animateTo(destination: Float) {
        stop()
        target = destination
        lastFrame = 0L
        running = true
        choreographer.postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt =
            if (lastFrame == 0L) 0.001f
            else ((frameTimeNanos - lastFrame) * 1e-9f).coerceIn(0.001f, 0.032f)
        lastFrame = frameTimeNanos
        val opening = target >= 0.5f
        val stiffness = if (opening) OPEN_STIFFNESS else CLOSE_STIFFNESS
        val damping = if (opening) OPEN_DAMPING else CLOSE_DAMPING
        velocity += acceleration(progress - target, velocity, stiffness, damping) * dt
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
            if (running) choreographer.postFrameCallback(this)
        }
    }

    private fun acceleration(displacement: Float, speed: Float, stiffness: Float, damping: Float) =
        -stiffness * displacement - damping * speed

    private companion object {
        const val OPEN_STIFFNESS = 340f
        const val CLOSE_STIFFNESS = 380f
        const val OFFSET_STIFFNESS = 460f
        val OPEN_DAMPING = 2f * 0.90f * sqrt(OPEN_STIFFNESS)
        val CLOSE_DAMPING = 2f * 0.92f * sqrt(CLOSE_STIFFNESS)
        val OFFSET_DAMPING = 2f * 0.94f * sqrt(OFFSET_STIFFNESS)
    }
}
