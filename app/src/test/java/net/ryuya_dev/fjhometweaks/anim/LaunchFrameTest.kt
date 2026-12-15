package net.ryuya_dev.fjhometweaks.anim

import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchFrameTest {
    @Test
    fun standardAddItemActivityIsNeverHome() {
        val component = "${TweaksConfig.TARGET_PACKAGE}/.AddItemActivity"
        for (rollback in listOf(false, true)) {
            assertFalse(component, matchesHomeType(1, rollback) { error("通常タスクでカテゴリを参照しました") })
            assertFalse(matchesHomeType(4, rollback) { true })
            assertTrue(matchesHomeType(2, rollback) { false })
            assertEquals(rollback, matchesHomeType(3, rollback) { true })
            for (unknown in listOf(0, null)) {
                assertTrue(matchesHomeType(unknown, rollback) { true })
                assertFalse(matchesHomeType(unknown, rollback) { false })
            }
        }
    }

    @Test
    fun lowerIconFollowsHomeScaleAroundOffsetCenter() {
        val center = 1300f
        val top = scaleAboutCenter(2300f, center, 0.95f)
        val bottom = scaleAboutCenter(2420f, center, 0.95f)
        assertEquals(2250f, top, 0f)
        assertEquals(114f, bottom - top, 0f)
        assertEquals(2300f, scaleAboutCenter(top, center, 1f / 0.95f), 0.001f)
        assertEquals(2300f, scaleAboutCenter(2300f, center, 1f), 0f)
    }

    @Test
    fun horizontalArcLeadsVerticalProgressWithoutReversal() {
        assertEquals(0f, horizontalProgress(0f), 0f)
        assertEquals(1f, horizontalProgress(1f), 0f)
        assertEquals(0.593874f, horizontalProgress(0.5f), 0.000001f)
        var previous = 0f
        for (index in 1..99) {
            val p = index / 100f
            val x = horizontalProgress(p)
            assertTrue(x > p && x > previous && x < 1f)
            previous = x
        }
    }

    @Test
    fun cropKeepsHeaderAndCentersWidth() {
        mapCrop(1080, 2400, 108f, 108f) { left, top, width, height, scale ->
            assertEquals(0, left)
            assertEquals(0, top)
            assertEquals(1080, width)
            assertEquals(1080, height)
            assertEquals(0.1f, scale, 0f)
        }
        mapCrop(2400, 1080, 108f, 108f) { left, top, width, height, _ ->
            assertEquals(660, left)
            assertEquals(0, top)
            assertEquals(1080, width)
            assertEquals(1080, height)
        }
    }

    @Test
    fun shadowOnlyDuringTransition() {
        assertEquals(0f, shadowRadius(42f, 0f), 0f)
        assertEquals(42f, shadowRadius(42f, 0.5f), 0f)
        assertEquals(0f, shadowRadius(42f, 1f), 0f)
    }

    @Test
    fun overlayStaysOpaqueUntilAppCoversItInBothDirections() {
        assertEquals(0f, openingAlpha(0.04f, true), 0f)
        assertEquals(0.5f, openingAlpha(0.105f, true), 0.000001f)
        assertEquals(1f, openingAlpha(0.17f, true), 0f)
        assertEquals(1f, overlayAlpha(0.17f), 0f)
        assertEquals(0.5f, overlayAlpha(0.195f), 0.000001f)
        assertEquals(0f, overlayAlpha(0.22f), 0f)
        for (index in 0..1000) {
            val p = index / 1000f
            val app = openingAlpha(p, true)
            val icon = overlayAlpha(p)
            assertEquals(0f, (1f - app) * (1f - icon), 0f)
        }
    }

    @Test
    fun exitKeepsActualOpeningAlphaBeforeFadingWithOrWithoutOverlay() {
        assertEquals(0f, openingAlpha(0.01f, false), 0f)
        assertEquals(0.5f, openingAlpha(0.065f, false), 0.000001f)
        assertEquals(1f, openingAlpha(0.12f, false), 0f)
        for (hasOverlay in listOf(false, true)) {
            for (index in 0..1000) {
                val alpha = openingAlpha(index / 1000f, hasOverlay)
                assertEquals(alpha, exitAlpha(alpha, 0f), 0f)
                assertEquals(alpha, exitAlpha(alpha, 0.35f), 0f)
                assertEquals(alpha * 0.5f, exitAlpha(alpha, 0.645f), 0.000001f)
                assertEquals(0f, exitAlpha(alpha, 0.94f), 0f)
                assertEquals(0f, exitAlpha(alpha, 1f), 0f)
            }
        }
    }

    @Test
    fun switchPreservesScaleEvenAfterWaitingForNextTask() {
        val motion = ExitMotion(1f, 1f, 1_000_000_000L)
        assertEquals(0.95f, homeScaleFor(motion.advance(1_000_000_000L)), 0f)
        assertEquals(0.95f, homeScaleFor(motion.advance(1_600_000_000L)), 0f)
        assertEquals(0.5f, motion.advance(1_745_000_000L), 0f)
        assertEquals(0.125f, motion.remaining, 0f)
        assertEquals(0f, motion.advance(1_890_000_000L), 0f)
        val partial = ExitMotion(0f, 0.8f, 0L)
        assertEquals(0.8f, partial.advance(1L), 0f)
        assertEquals(0f, partial.advance(190_000_001L), 0f)
    }
}
