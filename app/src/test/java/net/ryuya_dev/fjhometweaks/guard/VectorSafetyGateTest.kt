package net.ryuya_dev.fjhometweaks.guard

import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState.CONTAMINATED
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState.HEALTHY
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState.RESTARTED
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState.ROOT_UNAVAILABLE
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState.UNKNOWN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorSafetyGateTest {
    private val gate = VectorSafetyGate
    private val first = ServerGeneration(1, 1234)
    private val restarted = ServerGeneration(2, 5678)
    private val daemon = VectorDaemon("12345678-1234-1234-1234-123456789abc", 2678, 197)
    private val clean = VectorReport(HEALTHY, daemon, first, "102:363")
    private val dirty = clean.copy(state = CONTAMINATED)

    @Test fun m08NormalBootAndRestartBoundaries() {
        for (server in listOf(ServerGeneration(2, 131659), ServerGeneration(2, 299999))) {
            assertEquals(UNKNOWN, gate.state(server, null))
            val state = gate.state(server, null, rootUnavailable = true)
            assertEquals(ROOT_UNAVAILABLE, state)
            assertTrue(gate.allowHost(UNKNOWN, server))
            assertTrue(gate.allowHotReload(state, server, false))
            assertTrue(state.allowsOperations)
            assertFalse(state.requiresReboot)
        }
        for (server in listOf(ServerGeneration(3, 1000), ServerGeneration(1, 300000))) {
            assertEquals(RESTARTED, gate.state(server, null, rootUnavailable = true))
            assertEquals(RESTARTED, gate.state(server, clean.copy(server = server)))
            assertFalse(gate.allowHotReload(UNKNOWN, server, false))
        }
        assertEquals(UNKNOWN, gate.state(null, null, rootUnavailable = true))
        assertTrue(RESTARTED.requiresReboot)
        assertTrue(CONTAMINATED.requiresReboot)
    }

    @Test fun restartTakesPrecedenceOverCleanProbeAfterEitherPropertyChanges() {
        assertEquals(UNKNOWN, gate.state(first, null))
        assertEquals(HEALTHY, gate.state(first, clean))
        assertEquals(RESTARTED, gate.state(restarted, null, first))
        assertEquals(RESTARTED, gate.state(first.copy(elapsed = 4321), null, first))
        assertEquals(RESTARTED, gate.state(first.copy(count = 2), clean))
        assertEquals(RESTARTED, gate.state(first.copy(elapsed = 4321), clean))
        assertEquals(RESTARTED, gate.state(restarted, clean.copy(server = restarted), first))
        assertEquals(UNKNOWN, gate.state(null, clean))
        assertNull(gate.merge(clean, null))
    }

    @Test fun contaminationSurvivesMissingResultsRecoveryAndServerRestarts() {
        val saved = VectorReport.parse(dirty.encode())
        assertEquals(dirty, saved)
        assertEquals(dirty, gate.merge(saved, null))
        assertEquals(dirty, gate.merge(saved, clean))
        assertEquals(dirty, gate.merge(saved, clean.copy(server = restarted)))
        assertEquals(CONTAMINATED, gate.state(restarted, saved))
        val health = RuntimeHealthGuard()
        health.vectorBlocked = true
        assertFalse(health.tripped)
        assertTrue(health.bypass)
        assertTrue(health.suppressWork)
        assertFalse(gate.allowHotReload(CONTAMINATED, first, health.tripped))
    }

    @Test fun neverReuseVerificationAfterDaemonChange() {
        for (next in listOf(
            daemon.copy(boot = "22345678-1234-1234-1234-123456789abc"),
            daemon.copy(pid = 3000),
            daemon.copy(ticks = 5555),
        )) {
            assertEquals(UNKNOWN, gate.state(first, clean, daemon = next))
            assertEquals(if (next.boot == daemon.boot) CONTAMINATED else UNKNOWN,
                gate.state(first, dirty, daemon = next))
            val fresh = clean.copy(daemon = next)
            assertEquals(if (next.boot == daemon.boot) dirty else fresh, gate.merge(dirty, fresh))
        }
    }

    @Test fun onHotReloadingRejectsBeforeRetirement() {
        assertTrue(gate.allowHotReload(UNKNOWN, first, false))
        assertTrue(gate.allowHotReload(HEALTHY, restarted, false))
        assertFalse(gate.allowHotReload(HEALTHY, restarted, true))
        assertFalse(gate.allowHotReload(UNKNOWN, null, false))
        assertFalse(gate.allowHotReload(RESTARTED, first, false))
        assertFalse(gate.allowHotReload(CONTAMINATED, first, false))
        assertFalse(gate.allowHost(RESTARTED, restarted))
        assertFalse(gate.allowHost(CONTAMINATED, first))
    }

    @Test fun serviceForceOnlyOverridesDuplicateSuppression() {
        for (state in listOf(CONTAMINATED, RESTARTED, UNKNOWN)) {
            for (force in listOf(true, false)) for (attempted in listOf(true, false)) {
                assertFalse(gate.allowRequest(state, force, attempted))
            }
        }
        assertTrue(gate.allowRequest(HEALTHY, false, false))
        assertFalse(gate.allowRequest(HEALTHY, false, true))
        assertTrue(gate.allowRequest(HEALTHY, true, true))
    }

    @Test fun rejectsMalformedProbeOutput() {
        assertEquals(clean, VectorReport.parse(clean.encode()))
        for (value in listOf(null, "", "HEALTHY", "UNKNOWN missing_fd", clean.encode() + "\nUNKNOWN",
            clean.encode().replace("2678", "0"), clean.encode().replace("102:363", "102:"),
            clean.encode().replace("2678", "2147483648"))) {
            assertNull(VectorReport.parse(value))
        }
    }
}
