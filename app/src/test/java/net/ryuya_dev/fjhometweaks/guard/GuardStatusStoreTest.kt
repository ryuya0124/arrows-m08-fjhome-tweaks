package net.ryuya_dev.fjhometweaks.guard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardStatusStoreTest {
    private val snapshot = GuardStatusStore.Snapshot(true, true, 3, 140, 12L, 20L, "safe_mode")

    @Test fun onlyCurrentBlockedReportsApply() {
        assertFalse(snapshot.copy(hasReport = false).isActiveBlocked(140, 0L))
        assertFalse(snapshot.copy(blocked = false).isActiveBlocked(140, 0L))
        assertFalse(snapshot.isActiveBlocked(139, 0L))
        assertFalse(snapshot.isActiveBlocked(141, 0L))
        assertTrue(snapshot.isActiveBlocked(140, -1L))
        assertTrue(snapshot.isActiveBlocked(140, 0L))
        assertTrue(snapshot.isActiveBlocked(140, 11L))
        assertTrue(snapshot.isActiveBlocked(140, 12L))
        assertFalse(snapshot.isActiveBlocked(140, 13L))
    }

    @Test fun snapshotReadNeverWaitsForTheWriterMonitor() {
        val reader = java.util.concurrent.FutureTask { GuardStatusStore.readSnapshot() }
        synchronized(GuardStatusStore) {
            kotlin.concurrent.thread(isDaemon = true) { reader.run() }
            assertFalse(reader.get(2, java.util.concurrent.TimeUnit.SECONDS).hasReport)
        }
    }
}
