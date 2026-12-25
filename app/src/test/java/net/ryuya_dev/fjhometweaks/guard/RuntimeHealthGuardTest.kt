package net.ryuya_dev.fjhometweaks.guard

import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHealthGuardTest {
    private val normal = HealthSample(1024 * 1024, 100, 40, false, 300, 1000, 0.5)

    @Test fun missingOrInvalidValuesDoNotBecomeZero() {
        assertEquals(Health.NORMAL, HealthPolicy().update(HealthSample(), 0))
        assertEquals(Health.PRESSURE, HealthPolicy().update(HealthSample(300 * 1024), 0))
        assertEquals(mapOf("SwapFree" to 0L), parseMemory(sequenceOf(
            "MemAvailable:      invalid kB", "SwapTotal: -1 kB", "SwapFree:   0 kB", "MemFree: 1 kB",
        )))
        assertEquals(1024L, parseFdLimit(sequenceOf("Max open files     1024     4096     files")))
        assertNull(parseFdLimit(sequenceOf("Max open files    unlimited  unlimited")))
        assertFalse(isFdExhausted(IOException("EACCES")))
        assertTrue(isFdExhausted(IOException("失敗", IOException("EMFILE"))))
        assertEquals(Health.STOPPED, HealthPolicy().update(HealthSample(tooManyFiles = true), 0))
    }

    @Test fun memoryAndSwapBoundaries() {
        fun read(mib: Long, free: Long) = HealthPolicy().update(
            normal.copy(available = mib * 1024, swapFree = free), 0)
        assertEquals(Health.NORMAL, read(512, 0))
        assertEquals(Health.PRESSURE, read(511, 15))
        assertEquals(Health.STOPPED, read(511, 14))
        assertEquals(Health.PRESSURE, read(256, 100))
        assertEquals(Health.STOPPED, read(255, 100))
        assertEquals(Health.STOPPED, HealthPolicy().update(normal.copy(lowMemory = true), 0))
        assertEquals(Health.PRESSURE, HealthPolicy().update(
            normal.copy(available = 300 * 1024, swapTotal = 0, swapFree = 0), 0))
    }

    @Test fun fdThresholdsUseBaselineAndStrictRatios() {
        fun read(initial: Int, count: Int): Health {
            val policy = HealthPolicy()
            policy.update(normal.copy(fdCount = initial), 0)
            return policy.update(normal.copy(fdCount = count), 1000)
        }
        assertEquals(Health.PRESSURE, read(300, 600))
        assertEquals(Health.PRESSURE, read(346, 601))
        assertEquals(Health.STOPPED, read(345, 601))
        assertEquals(Health.PRESSURE, read(790, 800))
        assertEquals(Health.STOPPED, read(790, 801))
        assertEquals(Health.STOPPED, HealthPolicy().update(normal.copy(fdCount = 801), 0))
    }

    @Test fun heapRequiresConsecutiveSamples() {
        val policy = HealthPolicy()
        val high = normal.copy(heapRatio = 0.93)
        assertEquals(Health.PRESSURE, policy.update(high, 0))
        assertEquals(Health.PRESSURE, policy.update(high, 2000))
        assertEquals(Health.PRESSURE, policy.update(high.copy(heapRatio = 0.92), 4000))
        assertEquals(Health.PRESSURE, policy.update(high, 6000))
        assertEquals(Health.PRESSURE, policy.update(high, 8000))
        assertEquals(Health.STOPPED, policy.update(high, 10000))
    }

    @Test fun recoveryRequiresThirtySecondsOfConfirmedHealth() {
        val policy = HealthPolicy(initiallyStopped = true)
        assertEquals(Health.STOPPED, policy.update(normal, 0))
        assertEquals(Health.STOPPED, policy.update(normal.copy(fdLimit = null), 29_000))
        assertEquals(Health.STOPPED, policy.update(normal, 30_000))
        assertEquals(Health.STOPPED, policy.update(normal.copy(available = null), 59_000))
        assertEquals(Health.STOPPED, policy.update(normal, 60_000))
        assertEquals(Health.STOPPED, policy.update(normal, 89_999))
        assertEquals(Health.NORMAL, policy.update(normal, 90_000))
    }

    @Test fun repeatedStartDoesNotReplacePolicyOrScheduleAnotherMonitor() {
        val scheduled = mutableListOf<Runnable>()
        val scheduler = object : ScheduledThreadPoolExecutor(1) {
            override fun execute(command: Runnable) {
                scheduled.add(command)
            }
        }
        val guard = RuntimeHealthGuard()
        try {
            guard.start(scheduler, { null }, initiallyStopped = true) {}
            guard.start(scheduler, { null }, initiallyStopped = false) {}
            assertEquals(1, scheduled.size)
            assertTrue(guard.bypass)
            guard.retire()
            scheduled.single().run()
            assertTrue(scheduler.queue.isEmpty())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test fun vectorAndMemoryStopsRecoverIndependentlyWithoutFastVectorPolling() {
        val guard = RuntimeHealthGuard()
        val scheduler = object : ScheduledThreadPoolExecutor(1) {
            override fun execute(command: Runnable) = Unit
        }
        try {
            guard.start(scheduler, { null }, initiallyStopped = true) {}
            assertEquals(2L, guard.intervalSeconds)
            guard.vectorBlocked = true
            guard.vectorBlocked = true
            assertEquals(1, guard.pauses)
            assertEquals(10L, guard.intervalSeconds)
            guard.vectorBlocked = false
            assertTrue(guard.memoryStopped && guard.bypass)
            assertEquals(2L, guard.intervalSeconds)
        } finally {
            scheduler.shutdownNow()
        }
    }
}
