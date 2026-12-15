package net.ryuya_dev.fjhometweaks.ui

import net.ryuya_dev.fjhometweaks.guard.ServerGeneration
import net.ryuya_dev.fjhometweaks.guard.VectorBaseline
import net.ryuya_dev.fjhometweaks.guard.VectorDaemon
import net.ryuya_dev.fjhometweaks.guard.VectorReport
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyGate
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState
import net.ryuya_dev.fjhometweaks.ui.VectorDiagnostics.Output
import net.ryuya_dev.fjhometweaks.ui.VectorDiagnostics.Record
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorDiagnosticsTest {
    private val server = ServerGeneration(2, 131659)
    private val daemon = VectorDaemon("12345678-1234-1234-1234-123456789abc", 1024, 187)
    private val clean = VectorReport(VectorSafetyState.HEALTHY, daemon, server, "102:363")
    private val dirty = clean.copy(state = VectorSafetyState.CONTAMINATED)

    @Test fun baselineSurvivesRepeatedDeniedProbesAndManagerRestart() {
        val initial = VectorDiagnostics.resolve(emptyList(), "ro.boottime.init:123", server, server, null)
        val saved = Record(baseline = VectorBaseline.parse(initial.baseline?.encode()))
        assertEquals(server, saved.baseline?.server)
        val changed = server.copy(elapsed = server.elapsed + 1)
        var record = saved
        repeat(3) {
            record = VectorDiagnostics.resolve(listOf(record), "ro.boottime.init:123", changed, changed, null)
            assertEquals(saved, record)
            assertEquals(VectorSafetyState.RESTARTED,
                VectorSafetyGate.state(changed, record.report, record.baseline?.server, rootUnavailable = true))
        }
        val next = VectorDiagnostics.resolve(listOf(record), "ro.boottime.init:456", changed, changed, null)
        assertEquals(changed, next.baseline?.server)
        assertNull(VectorDiagnostics.resolve(emptyList(), "ro.boottime.init:123", server.copy(count = 3), null, null).baseline)
    }

    @Test fun serverChangeDuringProbeIsNotAcceptedAsFirstBoot() {
        val first = server.copy(count = 1)
        val result = VectorDiagnostics.resolve(emptyList(), "ro.boottime.init:123", first, server, clean)
        assertEquals(VectorSafetyState.RESTARTED, VectorSafetyGate.state(server, result.report, result.baseline?.server))
    }

    @Test fun usesLegacyReportOnlyForMatchingKernel() {
        val first = server.copy(count = 1)
        val legacy = Record(clean.copy(server = first))
        val same = VectorDiagnostics.resolve(listOf(legacy), null, server, server, clean)
        assertEquals(first, same.baseline?.server)
        val next = clean.copy(daemon = daemon.copy(boot = "32345678-1234-1234-1234-123456789abc"))
        assertEquals(server, VectorDiagnostics.resolve(listOf(legacy), null, server, server, next).baseline?.server)
    }

    @Test fun onlyANewKernelCanReleaseContamination() {
        val saved = listOf(Record(clean), Record(dirty, VectorBaseline(server, "ro.boottime.init:123", daemon.boot)))
        for (probe in listOf(null, clean.copy(daemon = daemon.copy(pid = 2048, ticks = 500)))) {
            val record = VectorDiagnostics.resolve(saved, "ro.boottime.init:123", server, server, probe)
            assertEquals(dirty, record.report)
        }
        val fresh = clean.copy(daemon = daemon.copy(boot = "22345678-1234-1234-1234-123456789abc"))
        assertEquals(fresh, VectorDiagnostics.resolve(saved, "ro.boottime.init:456", server, server, fresh).report)
    }

    @Test fun deniedSuIsDistinctFromFailedRootProbe() {
        assertTrue(VectorDiagnostics.parseProbe(Output(1, "")).rootUnavailable)
        for (output in listOf(null, Output(1, "FJHOME_ROOT\nUNKNOWN"), Output(0, "malformed"))) {
            val probe = VectorDiagnostics.parseProbe(output)
            assertFalse(probe.rootUnavailable)
            assertNull(probe.report)
        }
        assertEquals(dirty, VectorDiagnostics.parseProbe(Output(0, "FJHOME_ROOT\n${dirty.encode()}")).report)
    }

    @Test(timeout = 5000) fun drainsLargeOutputWithoutHangingOrAcceptingTruncatedData() {
        assertNull(VectorDiagnostics.runCommand("/bin/sh", "-c", "head -c 1048576 /dev/zero"))
        assertEquals(Output(1, "denied"), VectorDiagnostics.runCommand("/bin/sh", "-c", "echo denied; exit 1"))
    }
}
