package net.ryuya_dev.fjhometweaks.guard

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashGuardTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun thirdAttemptRunsAndBlocksTheNextUntilHealthy() {
        var current = CrashGuard.State()
        for (attempt in 1..3) {
            val result = CrashGuard.evaluateBegin(current, 140, "host", 10L)
            assertTrue(result.allowed)
            current = result.state
            assertEquals(attempt, current.strikes)
            assertEquals(attempt == 3, current.disabled)
        }
        val blocked = CrashGuard.evaluateBegin(current, 140, "host", 10L)
        assertFalse(blocked.allowed)
        assertEquals(current, blocked.state)
        val healthy = CrashGuard.evaluateHealthy(140, "host", 10L)
        assertEquals(current.copy(strikes = 0, disabled = false, attemptId = "", startedAt = 0, pendingStrike = false), healthy)
        assertEquals(1, CrashGuard.evaluateBegin(healthy, 140, "host", 10L).state.strikes)
    }

    @Test fun versionHostAndResetEpochIndependentlyClearBlock() {
        val blocked = CrashGuard.State(140, "host", 3, true, 10L)
        assertFalse(CrashGuard.evaluateBegin(blocked, 140, "host", 0L).allowed)
        for (expected in listOf(
            CrashGuard.State(141, "host", 1, false, 10L),
            CrashGuard.State(140, "new", 1, false, 10L),
            CrashGuard.State(140, "host", 1, false, 11L),
        )) {
            val result = CrashGuard.evaluateBegin(
                blocked, expected.moduleVersion, expected.hostSignature, expected.resetEpoch,
            )
            assertTrue(result.allowed)
            assertEquals(expected, result.state.copy(attemptId = "", startedAt = 0, pendingStrike = false))
        }
    }

    @Test fun stateRoundTripReplacementAndFailedRenameLeaveNoTemporaryFiles() {
        val file = File(folder.root, "guard.properties")
        assertEquals(CrashGuard.State(), CrashGuard.readState(file))
        val blocked = CrashGuard.State(140, "ホスト=1|split", 3, true, 99L)
        val healthy = CrashGuard.evaluateHealthy(140, blocked.hostSignature, 99L)
        for (state in listOf(blocked, healthy)) {
            assertTrue(CrashGuard.writeState(file, state))
            assertEquals(state, CrashGuard.readState(file))
            assertEquals(listOf(file), folder.root.listFiles()!!.toList())
        }
        assertFalse(CrashGuard.writeState(folder.newFolder("occupied"), blocked))
        assertFalse(folder.root.listFiles()!!.any { it.extension == "tmp" })
    }

    @Test fun reloadReplacesAttemptWithoutAddingStrikesOrAcceptingStaleTimer() {
        val file = File(folder.root, "guard.properties")
        val first = CrashGuard.beginAttempt(file, "host", 140, pid = 10).state
        val next = CrashGuard.beginAttempt(file, "host", 140, pid = 10,
            reloading = true, priorAttemptId = first.attemptId).state
        assertEquals(1, next.strikes)
        assertTrue(first.attemptId.isNotEmpty() && first.attemptId != next.attemptId)
        assertFalse(CrashGuard.markHealthy(file, first.attemptId))
        assertEquals(next, CrashGuard.readState(file))
        assertTrue(CrashGuard.markHealthy(file, next.attemptId))
        assertFalse(CrashGuard.markHealthy(file, next.attemptId))
        val reload = CrashGuard.beginAttempt(file, "host", 140, reloading = true)
        assertEquals(0, reload.state.strikes)
    }

    @Test fun reloadDuringThirdAttemptPreservesPermissionButDoesNotBypassBlockedBoot() {
        val third = CrashGuard.State(140, "host", 3, true, 0, "third", 10, 500, pendingStrike = true)
        val reload = CrashGuard.evaluateBegin(third, 140, "host", reloading = true, priorAttemptId = "third")
        assertTrue(reload.allowed)
        assertEquals(3, reload.state.strikes)
        assertFalse(CrashGuard.evaluateBegin(third, 140, "host", reloading = true).allowed)
    }

    @Test fun onlyMatchingLowMemoryExitCancelsPendingStrikeAndTemporarilyPauses() {
        val third = CrashGuard.State(140, "host", 3, true, 0, "third", 10, 500, pendingStrike = true)
        val exit = CrashGuard.PreviousExit(10, 600, true)
        val result = CrashGuard.evaluateBegin(third, 140, "host", pid = 11, previousExit = exit)
        assertTrue(result.allowed && result.temporaryPause)
        assertEquals(2, result.state.strikes)
        assertFalse(result.state.disabled)
        val again = CrashGuard.evaluateBegin(result.state, 140, "host", pid = 12,
            previousExit = CrashGuard.PreviousExit(11, result.state.startedAt + 1, true))
        assertTrue(again.allowed && again.temporaryPause)
        assertEquals(2, again.state.strikes)
        for (other in listOf(exit.copy(timestamp = 499), exit.copy(pid = 9), exit.copy(lowMemory = false))) {
            val blocked = CrashGuard.evaluateBegin(third, 140, "host", previousExit = other)
            assertFalse(blocked.allowed || blocked.temporaryPause)
        }
    }

    @Test fun lowMemoryAfterHealthyStillPausesWithoutAddingStrike() {
        val file = File(folder.root, "guard.properties")
        val healthy = CrashGuard.beginAttempt(file, "host", 140, pid = 10).state
        assertTrue(CrashGuard.markHealthy(file, healthy.attemptId))
        val exit = CrashGuard.PreviousExit(10, healthy.startedAt + 10_000, true)
        val next = CrashGuard.beginAttempt(file, "host", 140, pid = 11, previousExit = exit)
        assertTrue(next.temporaryPause)
        assertEquals(0, next.state.strikes)
    }

    @Test fun versionChangePreservesLastKnownEpochWhenPreferencesAreUnavailable() {
        val blocked = CrashGuard.State(144, "host", CrashGuard.MAX_STRIKES, true, 42L)
        for (reloading in listOf(false, true)) {
            val result = CrashGuard.evaluateBegin(blocked, 145, "host", 0L, reloading = reloading)
            assertTrue(result.allowed)
            assertEquals(42L, result.state.resetEpoch)
            assertEquals(if (reloading) 0 else 1, result.state.strikes)
        }
        assertEquals(43L, CrashGuard.evaluateBegin(blocked, 145, "host", 43L).state.resetEpoch)
    }

    @Test fun blockedAttemptPersistsMissingDisabledFlag() {
        val file = folder.newFile("guard.properties")
        val current = CrashGuard.State(145, "host", CrashGuard.MAX_STRIKES, disabled = false, resetEpoch = 7L)
        assertTrue(CrashGuard.writeState(file, current))
        val result = CrashGuard.beginAttempt(file, "host", 145)
        assertFalse(result.allowed)
        assertEquals(current.copy(disabled = true), CrashGuard.readState(file))
    }
}
