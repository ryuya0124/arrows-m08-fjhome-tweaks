package net.ryuya_dev.fjhometweaks.anim

import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpringProgressAnimatorTest {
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

        fun tick(): Int {
            val next = checkNotNull(callback)
            callback = null
            val nanos = frame++ * 1_000_000_000L / hz
            next.doFrame(1_000_000_000L + nanos)
            return (nanos / 1_000_000.0).roundToInt()
        }
    }

    private class Run(hz: Int) {
        val frames = Frames(hz)
        var committed: Boolean? = null
        val animator = SpringProgressAnimator({ _, _, _ -> }, { committed = it }, frames)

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
            var ninetyFive = -1
            repeat(150) {
                val ms = frames.tick()
                val fraction = (animator.progress - start) / distance
                if (half < 0 && fraction >= 0.50f) half = ms
                if (ninety < 0 && fraction >= 0.90f) ninety = ms
                if (ninetyFive < 0 && fraction >= 0.95f) ninetyFive = ms
                if (animator.atRest) {
                    assertEquals(animator.target, animator.progress, 0f)
                    assertEquals(animator.target == 1f, committed)
                    return Times(half, ninety, ninetyFive, ms)
                }
            }
            error("バネが収束しませんでした")
        }
    }

    private data class Times(val half: Int, val ninety: Int, val ninetyFive: Int, val settle: Int)

    @Test fun reverseCloseMatchesOpeningAtBothFrameRates() {
        for (hz in listOf(60, 120)) {
            val opening = Run(hz).apply { animator.startOpen() }.measure()
            println("${hz}Hz open $opening")
            assertTrue(opening.ninety >= 175)
            assertTrue(opening.settle >= 400)
            for (speed in listOf(-2f, -8f)) {
                val closing = Run(hz).apply { close(speed) }.measure()
                println("${hz}Hz close v=$speed $closing")
                assertTrue(abs(opening.half - closing.half) <= 17)
                assertTrue(abs(opening.ninety - closing.ninety) <= 25)
                assertTrue(abs(opening.ninetyFive - closing.ninetyFive) <= 17)
                assertTrue(abs(opening.settle - closing.settle) <= 35)
            }
        }
    }

    @Test fun fastFlickSelectsHomeAndCapsInitialSpeed() {
        fun firstProgress(speed: Float): Float {
            val run = Run(60)
            run.close(speed)
            run.frames.tick()
            return run.animator.progress
        }

        val fast = firstProgress(-8f)
        assertTrue(fast in 0.748f..0.749f)
        assertEquals(fast, firstProgress(-80f), 0f)
        assertTrue(firstProgress(-2f) > fast)
    }

    @Test fun resumeOpenSettlesFromPartialClose() {
        val run = Run(60)
        run.close(-8f)
        repeat(5) { run.frames.tick() }
        val partial = run.animator.progress
        assertTrue(partial > 0f && partial < 0.75f)
        run.animator.resumeOpen()
        assertEquals(partial, run.animator.progress, 0f)
        run.measure()
        assertEquals(true, run.committed)
        assertEquals(1f, run.animator.progress, 0f)
    }
}
