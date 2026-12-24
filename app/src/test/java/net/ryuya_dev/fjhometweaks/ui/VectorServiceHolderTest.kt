package net.ryuya_dev.fjhometweaks.ui

import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState
import org.junit.Assert.assertEquals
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

    @Test fun consecutiveEditsCompleteIndividuallyButOnlyLatestRenders() {
        val events = mutableListOf<String>()
        var latest = 1
        fun request(id: Int) = VectorServiceHolder.Request(
            attached = { true },
            sameService = { true },
            latest = { latest == id },
            finishAfterDetach = false,
            complete = { events += "$id:$it" },
        )
        val first = request(1)
        latest = 2
        val second = request(2)
        assertFalse(first.active())
        assertTrue(first.canEdit())
        first.deliver(true) { events += "render1" }
        assertTrue(second.canEdit())
        second.deliver(false) { events += "render2" }
        assertEquals(listOf("1:true", "render2", "2:false"), events)
    }

    @Test fun serviceReplacementReportsSkippedEditWithoutRenderingOldData() {
        val replies = mutableListOf<Boolean>()
        val request = VectorServiceHolder.Request(
            attached = { true }, sameService = { false }, latest = { true },
            finishAfterDetach = true, complete = { replies += it },
        )
        assertFalse(request.canEdit())
        request.deliver(false) { error("旧サービスの表示が残っています") }
        assertEquals(listOf(false), replies)
    }

    @Test fun detachedScreenOnlyAllowsExplicitBackgroundWritesAndNeverReceivesCallbacks() {
        for (finish in listOf(true, false)) {
            val request = VectorServiceHolder.Request(
                attached = { false }, sameService = { true }, latest = { true },
                finishAfterDetach = finish, complete = { error("切断済みの画面に通知しました") },
            )
            assertEquals(finish, request.canEdit())
            request.deliver(true) { error("切断済みの画面を更新しました") }
        }
    }
}
