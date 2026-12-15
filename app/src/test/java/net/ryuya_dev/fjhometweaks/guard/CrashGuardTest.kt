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
        assertEquals(current.copy(strikes = 0, disabled = false), healthy)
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
            assertEquals(expected, result.state)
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
}
