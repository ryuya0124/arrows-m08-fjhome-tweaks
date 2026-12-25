package net.ryuya_dev.fjhometweaks.ui

import android.content.SharedPreferences
import java.lang.reflect.Proxy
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
    private val stamp = "ro.boottime.init:123"
    private val baseline = VectorBaseline(server, stamp, daemon.boot)

    @Test fun normalStartupSkipsProbeAndNeverReturnsAnOldHealthyReport() {
        val healthy = VectorDiagnostics.Result(VectorSafetyState.HEALTHY)
        assertEquals(healthy, VectorDiagnostics.quickResult(emptyList(), stamp, server))
        val saved = listOf(Record(clean, baseline))
        assertEquals(healthy, VectorDiagnostics.quickResult(saved, stamp, server))
        assertEquals(healthy, VectorDiagnostics.quickResult(saved, "ro.boottime.init:456", server.copy(count = 1)))
        assertNull(VectorDiagnostics.quickResult(saved, stamp, server, deep = true))
    }

    @Test fun missingAbnormalOrConflictingGenerationNeedsProbe() {
        for (current in listOf(null, server.copy(count = 3), server.copy(elapsed = 300_000))) {
            assertNull(VectorDiagnostics.quickResult(emptyList(), stamp, current))
        }
        val changed = baseline.copy(server = server.copy(elapsed = server.elapsed + 1))
        val saved = listOf(Record(clean, baseline), Record(baseline = changed))
        assertNull(VectorDiagnostics.quickResult(saved, stamp, server))
        assertNull(VectorDiagnostics.quickResult(saved.reversed(), stamp, server))
    }

    @Test fun knownContaminationIsImmediateButNewBootNeedsVerification() {
        val saved = listOf(Record(clean, baseline), Record(dirty, baseline))
        val blocked = VectorDiagnostics.Result(VectorSafetyState.CONTAMINATED, dirty)
        assertEquals(blocked, VectorDiagnostics.quickResult(saved, stamp, server))
        assertEquals(blocked, VectorDiagnostics.quickResult(saved, stamp, null))
        assertEquals(blocked, VectorDiagnostics.quickResult(saved, stamp, server.copy(count = 3)))
        assertNull(VectorDiagnostics.quickResult(saved, "ro.boottime.init:456", server))
        assertNull(VectorDiagnostics.quickResult(saved, null, server))
        assertNull(VectorDiagnostics.quickResult(listOf(Record(dirty)), stamp, server))
    }

    @Test fun firstProbeAfterRestartPinsContaminationWithoutANormalBaseline() {
        val restarted = server.copy(count = 3)
        val report = dirty.copy(server = restarted)
        val record = VectorDiagnostics.resolve(emptyList(), stamp, restarted, restarted, report)
        assertNull(record.baseline)
        assertEquals(VectorDiagnostics.Result(VectorSafetyState.CONTAMINATED, report),
            VectorDiagnostics.quickResult(listOf(record), stamp, restarted))
        val newStamp = "ro.boottime.init:456"
        val denied = VectorDiagnostics.resolve(listOf(record), newStamp, server, server, null)
        assertEquals(report, denied.report)
        assertNull(VectorDiagnostics.quickResult(listOf(denied), newStamp, server))
        val fresh = clean.copy(daemon = daemon.copy(boot = "22345678-1234-1234-1234-123456789abc"))
        val next = VectorDiagnostics.resolve(listOf(denied), newStamp, server, server, fresh)
        assertEquals(clean.state, next.report?.state)
        assertNull(next.contaminationStamp)
    }

    @Test fun confirmedBaselineNeedsNoEditorAndFirstWriteLeavesReportAlone() {
        val calls = mutableListOf<String>()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) {
            instance, method, args ->
            calls += method.name
            when (method.name) {
                "putString" -> {
                    assertEquals(VectorSafetyGate.BASELINE_KEY, args[0])
                    assertEquals(baseline.encode(), args[1])
                    instance
                }
                "commit" -> true
                else -> error(method.name)
            }
        }
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
            _, method, _ ->
            calls += method.name
            editor
        } as SharedPreferences
        val writes = VectorDiagnostics.Persistence()
        assertTrue(writes.saveBaseline(prefs, Record(clean), baseline))
        assertEquals(listOf("edit", "putString", "commit"), calls)
        calls.clear()
        assertTrue(writes.saveBaseline(prefs, Record(clean, baseline), baseline))
        assertTrue(calls.isEmpty())
    }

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

    @Test fun failedRemoteBaselineIsRetriedEvenIfLocalAndRemoteMapsAlreadyMatch() {
        val local = VectorDiagnostics.Persistence()
        val remote = VectorDiagnostics.Persistence()
        var commits = 0
        var inMemory: VectorBaseline? = null
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) {
            instance, method, args ->
            when (method.name) {
                "putString" -> {
                    inMemory = VectorBaseline.parse(args[1] as String)
                    instance
                }
                "commit" -> ++commits != 2
                else -> error(method.name)
            }
        }
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
            _, _, _ -> editor
        } as SharedPreferences
        fun save(writes: VectorDiagnostics.Persistence) =
            writes.saveBaseline(prefs, Record(baseline = inMemory), baseline)
        assertTrue(save(local))
        assertFalse(save(remote))
        assertEquals(baseline, inMemory)
        assertTrue(save(local))
        assertEquals(2, commits)
        assertTrue(save(remote))
        assertTrue(save(remote))
        assertEquals(3, commits)
        assertTrue(save(VectorDiagnostics.Persistence()))
        assertEquals(4, commits)
    }
}
