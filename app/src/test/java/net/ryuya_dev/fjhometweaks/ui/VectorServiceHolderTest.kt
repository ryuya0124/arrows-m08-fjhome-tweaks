package net.ryuya_dev.fjhometweaks.ui

import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorServiceHolderTest {
    @Test fun forceCannotReserveUnsafeTargetOrClearAttemptHistory() {
        val attempts = VectorServiceHolder.ReloadAttempts()
        val healthy = VectorSafetyState.HEALTHY
        assertTrue(attempts.reserve("old", healthy, force = false))
        val unprivileged = VectorSafetyState.ROOT_UNAVAILABLE
        assertTrue(attempts.reserve("m08", unprivileged, force = false))
        assertFalse(attempts.reserve("m08", unprivileged, force = false))
        assertTrue(attempts.reserve("m08", unprivileged, force = true))
        for (state in listOf(VectorSafetyState.CONTAMINATED, VectorSafetyState.RESTARTED, VectorSafetyState.UNKNOWN)) {
            assertFalse(attempts.reserve("old", state, force = true))
            assertFalse(attempts.reserve("new", state, force = true))
        }
        assertFalse(attempts.reserve("old", healthy, force = false))
        assertTrue(attempts.reserve("new", healthy, force = false))
        assertTrue(attempts.reserve("old", healthy, force = true))
        attempts.failed("old")
        assertTrue(attempts.reserve("old", healthy, force = false))
    }
}
