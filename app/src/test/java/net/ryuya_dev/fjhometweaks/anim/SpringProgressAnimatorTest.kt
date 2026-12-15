package net.ryuya_dev.fjhometweaks.anim

import android.view.Choreographer
import kotlin.math.exp
import kotlin.math.roundToInt
import net.ryuya_dev.fjhometweaks.config.AnimationParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpringProgressAnimatorTest {
    private val curve = CubicBezierCurve(0.22f, 0.60f, 0.16f, 1f)
    private val durationSeconds = 0.420f

    private class Frames(private val hz: Int) : SpringProgressAnimator.Frames {
        private var frame = 0
        private var callback: Choreographer.FrameCallback? = null

        override fun uptimeMillis() = 1000L + frame * 1000L / hz

        override fun post(callback: Choreographer.FrameCallback) {
            check(this.callback == null)
            this.callback = callback
        }

        override fun remove(callback: Choreographer.FrameCallback) {
            if (this.callback === callback) this.callback = null
        }

        fun tick(skip: Int = 0): Int {
            frame += skip
            val next = checkNotNull(callback)
            callback = null
            val nanos = frame++ * 1_000_000_000L / hz
            next.doFrame(1_000_000_000L + nanos)
            return (nanos / 1_000_000.0).roundToInt()
        }
    }

    private class Run(hz: Int, params: AnimationParams = AnimationParams.DEFAULT) {
        val frames = Frames(hz)
        var committed: Boolean? = null
        val animator = SpringProgressAnimator({ _, _, _ -> }, { committed = it }, frames, params)

        fun close(speed: Float) {
            animator.beginScrub()
            animator.updateScrub(0.75f, 0f, 0f)
            // 縦方向の速度に頼らず、進捗速度だけでホームへ戻れることを確かめる。
            animator.endScrub(speed, 0f)
            assertEquals(0f, animator.target, 0f)
        }

        fun measure(): Times {
            val start = animator.progress
            val distance = animator.target - start
            var half = -1
            var ninety = -1
            var ninetyNine = -1
            repeat(150) {
                val ms = frames.tick()
                val fraction = (animator.progress - start) / distance
                if (half < 0 && fraction >= 0.50f) half = ms
                if (ninety < 0 && fraction >= 0.90f) ninety = ms
                if (ninetyNine < 0 && fraction >= 0.99f) ninetyNine = ms
                if (animator.atRest) {
                    assertEquals(animator.target, animator.progress, 0f)
                    assertEquals(animator.target == 1f, committed)
                    return Times(half, ninety, ninetyNine, ms)
                }
            }
            error("バネが収束しませんでした")
        }
    }

    private data class Times(val half: Int, val ninety: Int, val ninetyNine: Int, val settle: Int)

    @Test
    fun backwardFrameTimeClampsToFirstSampleAndSettles() {
        val run = Run(60)
        run.animator.startOpen()
        run.frames.tick(600)
        val first = run.animator.progress
        run.frames.tick(-601)
        assertEquals(first, run.animator.progress, 0f)
        run.frames.tick(600)
        run.measure()
    }

    @Test
    fun invalidScrubSamplesAreIgnoredAndInvalidSpeedsSettleAsZero() {
        for (invalid in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
            val run = Run(60)
            with(run.animator) {
                beginScrub()
                updateScrub(0.75f, 4f, -6f)
                updateScrub(invalid, 1f, 2f)
                updateScrub(0f, invalid, 2f)
                updateScrub(0f, 1f, invalid)
                assertEquals(0.75f, progress, 0f)
                assertEquals(4f, offsetX, 0f)
                assertEquals(-6f, offsetY, 0f)
                endScrub(invalid, invalid)
                assertEquals(1f, target, 0f)
            }
            run.measure()
            assertEquals(true, run.committed)
        }
    }

    @Test
    fun defaultMilestonesIncludeOneFrameOfLookAheadAt120Hz() {
        for (hz in listOf(60, 120)) {
            val opening = Run(hz).apply { animator.startOpen() }.measure()
            // 連続時間の到達点から先読み分を引き、次のフレーム境界に切り上げる。
            val expected = if (hz == 60) Times(67, 200, 333, 417) else Times(67, 192, 325, 417)
            assertEquals(expected, opening)
            for (speed in listOf(-2f, -8f)) {
                val closing = Run(hz).apply { close(speed) }.measure()
                assertEquals(83, closing.half)
                assertEquals(183, closing.ninety)
                assertEquals(350, closing.settle)
            }
        }
    }

    @Test
    fun defaultHomeReturnSpringsReachScaleAndPositionMilestones() {
        val params = AnimationParams.DEFAULT
        fun checkCrossing(stiffness: Float, damping: Float, progress: Float, timeMs: Double) {
            val spring = SpringMotion(stiffness.toDouble(), damping.toDouble())
            spring.reset(0f, 0f, 1f)
            spring.sample((timeMs - 0.1) / 1000)
            assertTrue(spring.position < progress)
            spring.sample((timeMs + 0.1) / 1000)
            assertTrue(spring.position >= progress)
        }
        checkCrossing(params.closePosStiffness, params.closePosDamping, 0.90f, 195.6)
        checkCrossing(params.closeScaleStiffness, params.closeScaleDamping, 0.85f, 168.0)
        checkCrossing(params.closeScaleStiffness, params.closeScaleDamping, 0.90f, 191.9)
    }

    @Test
    fun reverseInheritsBezierVelocityThenUsesInverseTime() {
        for (hz in listOf(60, 120)) {
            val run = Run(hz)
            val animator = run.animator
            animator.startOpen()
            repeat(4) { run.frames.tick() }
            val u = animator.timelineProgress
            assertEquals((3f / hz + 1f / 120f) / durationSeconds, u, 0.000001f)
            val expected = SpringMotion(360.0, 0.925)
            expected.reset(curve.sample(u), curve.slope(u) / durationSeconds)
            animator.reverseToHome()
            assertEquals(curve.sample(u), animator.progress, 0f)
            expected.sample(1.0 / 120.0)
            run.frames.tick()
            assertEquals(expected.position, animator.progress, 0.000001f)
            assertEquals(curve.inverse(animator.progress), animator.timelineProgress, 0.000001f)
            run.measure()
            assertEquals(false, run.committed)
            assertEquals(0f, animator.timelineProgress, 0f)
        }
    }

    @Test
    fun scrubRetracesTheSameFadeInBothDirections() {
        for (hz in listOf(60, 120)) {
            val run = Run(hz)
            with(run.animator) {
                startOpen()
                repeat(5) { run.frames.tick() }
                val startTime = timelineProgress
                val startPosition = progress
                beginScrub()
                assertEquals(startTime, timelineProgress, 0.000001f)
                for (u in listOf(0.08f, 0.18f, 0.04f, 0.08f)) {
                    updateScrub(curve.sample(u), 0f, 0f)
                    assertEquals(u, timelineProgress, 0.000001f)
                    assertEquals(openingAlpha(u), openingAlpha(timelineProgress), 0.000001f)
                    assertEquals(overlayAlpha(u), overlayAlpha(timelineProgress), 0.000001f)
                }
                updateScrub(startPosition, 0f, 0f)
                assertEquals(startTime, timelineProgress, 0.000001f)
                endScrub(-2f, -800f)
                run.measure()
                assertEquals(0f, timelineProgress, 0f)
            }
        }
    }

    @Test
    fun overshootDoesNotEndTimedPlaybackEarly() {
        val run = Run(120, AnimationParams(openBezierY1 = 1.5f, openBezierY2 = 1.5f))
        run.animator.startOpen()
        repeat(25) { run.frames.tick() }
        assertTrue(run.animator.progress > 1f)
        assertEquals(25f / 120f / durationSeconds, run.animator.timelineProgress, 0.000001f)
        run.frames.tick(24)
        assertEquals(null, run.committed)
        run.frames.tick()
        assertEquals(1f, run.animator.progress, 0f)
        assertEquals(true, run.committed)
    }

    @Test
    fun customDurationAndCurveSurviveScrubAndResume() {
        val params = AnimationParams(openDurationMs = 300, openBezierX1 = 0.2f, openBezierY1 = 0.2f,
            openBezierX2 = 0.8f, openBezierY2 = 0.8f)
        val run = Run(120, params)
        with(run.animator) {
            startOpen()
            assertEquals(0f, timelineProgress, 0f)
            repeat(18) { run.frames.tick() }
            assertEquals(0.5f, progress, 0.000001f)
            beginScrub()
            updateScrub(0.7f, 10f, -30f)
            assertEquals(0.7f, timelineProgress, 0.000001f)
            endScrub(0f, 0f)
            run.frames.tick()
            assertEquals(progress, timelineProgress, 0.000001f)
            run.measure()
            assertEquals(1f, timelineProgress, 0f)
        }
    }

    @Test
    fun fastFlickSelectsHomeAndCapsInitialSpeed() {
        fun firstProgress(speed: Float): Float {
            val run = Run(60)
            run.close(speed)
            run.frames.tick()
            return run.animator.progress
        }

        val fast = firstProgress(-8f)
        // 初回も 120Hz の 1 フレーム分進む。強いフリック同士では同じ初速になる。
        assertEquals(0.739335f, fast, 0.000001f)
        assertEquals(fast, firstProgress(-80f), 0f)
        assertTrue(firstProgress(-2f) > fast)
    }

    @Test
    fun resumeOpenSettlesFromPartialClose() {
        for (hz in listOf(60, 120)) {
            val run = Run(hz)
            run.close(-8f)
            repeat(5) { run.frames.tick() }
            val partial = run.animator.progress
            assertTrue(partial > 0f && partial < 0.75f)
            run.animator.resumeOpen()
            assertEquals(partial, run.animator.progress, 0f)
            assertEquals(curve.inverse(partial), run.animator.timelineProgress, 0.000001f)
            run.frames.tick()
            assertEquals(curve.inverse(run.animator.progress), run.animator.timelineProgress, 0.000001f)
            run.measure()
            assertEquals(true, run.committed)
            assertEquals(1f, run.animator.progress, 0f)
            assertEquals(1f, run.animator.timelineProgress, 0f)
        }
    }

    @Test
    fun firstFrameFollowsImmediateZeroProgressDraw() {
        val frames = Frames(120)
        val samples = mutableListOf<Float>()
        val animator = SpringProgressAnimator({ p, _, _ -> samples.add(p) }, {}, frames)
        animator.startOpen()
        assertEquals(listOf(0f), samples)
        frames.tick()
        assertEquals(1_000_000_000L, animator.lastFrameTimeNanos)
        val firstTime = 1f / 120f / durationSeconds
        assertEquals(firstTime, animator.timelineProgress, 0.000001f)
        assertEquals(curve.sample(firstTime), samples.last(), 0.000001f)
    }

    @Test
    fun sameTimelineAtEveryRefreshRateAndAfterDroppedFrames() {
        fun sample(hz: Int, drop: Boolean, scrub: Boolean): List<Float> {
            val run = Run(hz)
            run.animator.startOpen()
            if (scrub) {
                run.animator.beginScrub()
                run.animator.updateScrub(0.75f, 40f, -130f)
                run.animator.endScrub(-2f, -900f)
            }
            run.frames.tick()
            // 1/6 秒はすべてのリフレッシュレートでフレーム境界になる。
            if (drop) run.frames.tick(hz / 6 - 1) else repeat(hz / 6) { run.frames.tick() }
            assertEquals(1_166_666_666L, run.animator.lastFrameTimeNanos)
            with(run.animator) {
                if (scrub) {
                    assertEquals(curve.inverse(progress), timelineProgress, 0.000001f)
                } else {
                    val time = (1f / 6f + 1f / 120f) / durationSeconds
                    assertEquals(time, timelineProgress, 0.000001f)
                    assertEquals(curve.sample(time), progress, 0.000001f)
                }
                return listOf(progress, timelineProgress, offsetX, offsetY)
            }
        }
        for (scrub in listOf(false, true)) {
            val expected = sample(60, false, scrub)
            for (hz in listOf(60, 90, 120, 144)) {
                assertEquals(expected, sample(hz, false, scrub))
                assertEquals(expected, sample(hz, true, scrub))
            }
        }
    }

    @Test
    fun criticalAndOverdampedSolutionsStayFinite() {
        val critical = SpringMotion(100.0, 1.0)
        critical.reset(1f, -2f)
        critical.sample(0.1)
        assertEquals(1.8 * exp(-1.0), critical.position.toDouble(), 1e-6)
        assertEquals(-10.0 * exp(-1.0), critical.velocity.toDouble(), 1e-6)
        val overdamped = SpringMotion(100.0, 1.25)
        overdamped.reset(1f, -5f)
        overdamped.sample(0.2)
        assertEquals(exp(-1.0), overdamped.position.toDouble(), 1e-6)
        assertEquals(-5.0 * exp(-1.0), overdamped.velocity.toDouble(), 1e-6)
        overdamped.sample(1000.0)
        assertEquals(0f, overdamped.position, 0f)
        assertEquals(0f, overdamped.velocity, 0f)
    }

    @Test
    fun droppedFrameCanSettleWithoutCatchingUp() {
        val run = Run(120)
        run.animator.startOpen()
        run.frames.tick()
        run.frames.tick(90)
        assertTrue(run.animator.atRest)
        assertEquals(true, run.committed)
    }
}
