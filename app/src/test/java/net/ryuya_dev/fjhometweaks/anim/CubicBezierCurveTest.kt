package net.ryuya_dev.fjhometweaks.anim

import net.ryuya_dev.fjhometweaks.config.AnimationParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CubicBezierCurveTest {
    private val curve = with(AnimationParams.DEFAULT) {
        CubicBezierCurve(openBezierX1, openBezierY1, openBezierX2, openBezierY2)
    }

    @Test fun galaxyMilestonesMatchFirmwareReport() {
        for ((position, ms) in listOf(0.5f to 62.63f, 0.9f to 173.79f, 0.99f to 385.66f)) {
            assertEquals(ms, curve.inverse(position) * 650f, 0.01f)
            assertEquals(position, curve.sample(ms / 650f), 0.0001f)
        }
    }

    @Test fun roundTripsTimeAndComputesTheInstantaneousSlope() {
        assertEquals(4.7f, curve.slope(0f), 0.00001f)
        for (index in 0..100) {
            val u = index / 100f
            assertEquals(u, curve.inverse(curve.sample(u)), 0.0001f)
            if (index in 1..99) {
                val numerical = (curve.sample(u + 0.0001f) - curve.sample(u - 0.0001f)) / 0.0002f
                assertEquals(numerical, curve.slope(u), 0.001f)
            }
        }
    }

    @Test fun endpointsAndVerticalTangentsStayFinite() {
        val flat = CubicBezierCurve(2f, 0f, -1f, 1f)
        for (test in listOf(curve, flat, WINDOW_ALPHA_CURVE, ICON_FADE_CURVE)) {
            for (u in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 0f)) {
                assertEquals(0f, test.sample(u), 0f)
                assertEquals(0f, test.inverse(u), 0f)
                assertTrue(test.slope(u).isFinite())
            }
            assertEquals(1f, test.sample(1f), 0f)
            assertEquals(1f, test.inverse(1f), 0f)
            for (index in 0..1000) assertTrue(test.slope(index / 1000f) in -100f..100f)
        }
        assertEquals(0.5f, flat.sample(0.5f), 0.00002f)
    }

    @Test fun inverseUsesFirstCrossingOnNonMonotoneCurves() {
        val multiple = CubicBezierCurve(1f / 3, 1.5f, 2f / 3, 0f)
        assertTrue(multiple.inverse(0.63f) < 0.3f)
        val overshoot = CubicBezierCurve(0.1f, 1.5f, 0.5f, 1.4f)
        assertTrue(overshoot.sample(0.5f) > 1f)
        for (test in listOf(multiple, overshoot)) {
            for (index in 0..1000) {
                val p = index / 1000f
                val u = test.inverse(p)
                assertTrue(u in 0f..1f)
                assertEquals(p, test.sample(u), 0.00001f)
            }
        }
    }
}
