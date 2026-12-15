package net.ryuya_dev.fjhometweaks.anim

import net.ryuya_dev.fjhometweaks.config.AnimationParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchFrameTest {
    @Test
    fun standardAddItemActivityIsNeverHome() {
        assertEquals(TaskKind.APP, classifyTask(1, null) { error("通常タスクでカテゴリを参照しました") })
        assertEquals(TaskKind.UNKNOWN, classifyTask(4, null) { true })
        assertEquals(TaskKind.HOME, classifyTask(2, null) { false })
        assertEquals(TaskKind.RECENTS, classifyTask(3, null) { true })
        for (unknown in listOf(0, null)) {
            assertEquals(TaskKind.HOME, classifyTask(unknown, null) { true })
            assertEquals(TaskKind.UNKNOWN, classifyTask(unknown, null) { false })
            assertEquals(TaskKind.HOME, classifyTask(unknown, 2) { false })
            assertEquals(TaskKind.RECENTS, classifyTask(unknown, 3) { false })
            assertEquals(TaskKind.APP, classifyTask(unknown, 1) { false })
        }
    }

    @Test fun inconsistentTargetsNeverBecomeApps() {
        assertEquals(TaskKind.UNKNOWN, classifyTask(null, 1) { true })
        for (type in listOf(2, 3, 4, 99)) {
            assertEquals(TaskKind.UNKNOWN, classifyTask(type, 1) { false })
            assertEquals(TaskKind.UNKNOWN, classifyTask(1, type) { false })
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
    fun defaultGeometryIsLinearAndPreviousArcIsSelectable() {
        val old = AnimationParams(openAspectCurve = 0.35f, openHorizontalExponent = 1.30f)
        assertEquals(0.4125f, aspectProgress(0.5f, old.openAspectCurve), 0.000001f)
        assertEquals(0.593874f, horizontalProgress(0.5f, old.openHorizontalExponent), 0.000001f)
        assertEquals(0.9f, homeScaleFor(0.5f, 0.8f), 0.000001f)
        assertEquals(0f, horizontalProgress(0f), 0f)
        assertEquals(1f, horizontalProgress(1f), 0f)
        var previous = 0f
        for (index in 1..99) {
            val p = index / 100f
            assertEquals(p, aspectProgress(p), 0f)
            assertEquals(p, horizontalProgress(p), 0f)
            val x = horizontalProgress(p, old.openHorizontalExponent)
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
    fun iconAndWindowFollowLinearTime() {
        assertEquals(0f, openingAlpha(0f), 0f)
        assertEquals(0.753804f, openingAlpha(0.02f), 0.000001f)
        assertEquals(0.875f, openingAlpha(31.25f / 650f), 0.000001f)
        assertEquals(1f, openingAlpha(250f / 650f), 0f)
        assertEquals(1f, overlayAlpha(0.02f), 0f)
        assertEquals(0.2f, overlayAlpha(0.02f + 0.13f / 8f), 0.000001f)
        assertEquals(0f, overlayAlpha(0.15f), 0f)
        val custom = AnimationParams(openDurationMs = 800, openWindowAlphaDurationMs = 400,
            openIconFadeStart = 0.25f, openIconFadeEnd = 0.5f)
        assertEquals(0.875f, openingAlpha(0.0625f, custom), 0.000001f)
        assertEquals(1f, overlayAlpha(0.25f, custom), 0f)
        assertEquals(0f, overlayAlpha(0.5f, custom), 0f)
        for (index in 1..1000) {
            val u = index / 1000f
            assertTrue(openingAlpha(u) >= openingAlpha((index - 1) / 1000f))
            assertTrue(overlayAlpha(u) <= overlayAlpha((index - 1) / 1000f))
        }
    }

    @Test
    fun exitKeepsActualOpeningAlphaBeforeFading() {
        for (index in 0..1000) {
            val alpha = openingAlpha(index / 1000f)
            assertEquals(alpha, exitAlpha(alpha, 0f), 0f)
            assertEquals(alpha, exitAlpha(alpha, 0.35f), 0f)
            assertEquals(alpha * 0.5f, exitAlpha(alpha, 0.645f), 0.000001f)
            assertEquals(0f, exitAlpha(alpha, 0.94f), 0f)
            assertEquals(0f, exitAlpha(alpha, 1f), 0f)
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
