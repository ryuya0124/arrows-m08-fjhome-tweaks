package net.ryuya_dev.fjhometweaks.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClosingIconTapTest {
    private val dock = TapBounds(500f, 2320f, 700f, 2530f)
    private val scaled = TapBounds(521f, 2200f, 679f, 2380f)

    @Test fun movingHotseatAcceptsItsVisibleAndFinalPositions() {
        for (y in listOf(2250f, 2410f, 2529f)) {
            val hit = ClosingIconHit<String>(600f, y)
            hit.consider("dock", scaled, dock, 0.22f)
            assertEquals("dock", hit.result())
        }
    }

    @Test fun fadedCellAcceptsOnlyItsFinalPosition() {
        for (y in listOf(2250f, 2410f)) {
            val hit = ClosingIconHit<String>(600f, y)
            hit.consider("dock", scaled, dock, 0f)
            assertEquals(if (y == 2410f) "dock" else null, hit.result())
        }
    }

    @Test fun labelIsInsideButGapsAndTrailingEdgesAreNot() {
        val folderCell = TapBounds(24f, 60f, 120f, 200f)
        val translated = TapBounds(24f, 230f, 120f, 370f)
        fun hit(x: Float, y: Float) = ClosingIconHit<String>(x, y).apply {
            consider("folder-app", translated, folderCell, 0.5f)
        }.result()
        assertEquals("folder-app", hit(70f, 365f))
        assertNull(hit(70f, 215f))
        assertNull(hit(120f, 150f))
        assertNull(hit(70f, 370f))
    }

    @Test fun currentCellTakesPrecedenceAndWidgetsBlockBothPositions() {
        val hit = ClosingIconHit<String>(600f, 2410f)
        hit.consider("dock", scaled, dock, 1f)
        hit.consider("visible", dock, scaled, 0.8f)
        assertEquals("visible", hit.result())
        hit.consider(null, dock, scaled, 1f)
        assertNull(hit.result())
        val other = ClosingIconHit<String>(600f, 2410f)
        other.consider(null, scaled, dock, 0f)
        other.consider("visible", dock, dock, 1f)
        assertNull(other.result())
    }

    private fun tap() = ClosingIconTap(100L, 4, 0, 600f, 2410f, 10, 300L)

    @Test fun onlyHomeDeliveryAuthorizesMonitorReleaseInEitherOrder() {
        val tap = tap()
        assertTrue(tap.matches(100L, 4))
        assertFalse(tap.matches(101L, 4))
        assertFalse(tap.matches(100L, 5))
        tap.up(130L)
        assertFalse(tap.claim())
        tap.confirmHomeDown()
        assertTrue(tap.claim())
        tap.confirmHomeDown()
        tap.up(130L)
        assertTrue(tap.ready())
        assertFalse(tap.claim())
    }

    @Test fun localCancelNeedsRealReleaseAndMonitorCancelIsFinal() {
        val tap = tap()
        tap.confirmHomeDown()
        tap.cancelDelivery(monitor = false)
        assertFalse(tap.claim())
        tap.up(130L)
        assertTrue(tap.claim())
        val canceled = tap()
        canceled.confirmHomeDown()
        canceled.cancelDelivery(monitor = true)
        canceled.up(130L)
        assertFalse(canceled.claim())
    }

    @Test fun swipeCannotBecomeATapByReturningToOrigin() {
        for ((x, y) in listOf(611f to 2410f, 600f to 2399f, 608f to 2418f, Float.NaN to 2410f)) {
            val tap = tap()
            tap.confirmHomeDown()
            tap.sample(x, y)
            tap.sample(600f, 2410f)
            tap.up(160L)
            assertFalse(tap.claim())
        }
    }

    @Test fun secondFingerPointerChangeOrLongPressRejectsRelease() {
        for (reject in listOf<(ClosingIconTap) -> Unit>(
            { it.checkPointer(2, 0) }, { it.checkPointer(1, 1) }, { it.up(400L) }, { it.up(99L) },
        )) {
            val tap = tap()
            tap.confirmHomeDown()
            reject(tap)
            tap.up(135L)
            assertFalse(tap.claim())
        }
    }

    @Test fun distinctAppDispatchesOnceAtSlopBoundaryWhileSameTaskWaitsForHome() {
        val icon = LauncherIcon("example/example.Main", 0)
        val closing = ClosingTask(42, icon)
        val launched = mutableListOf<String>()
        val state = HomeReopenState<String>(closing) { request, replay, _ ->
            if (replay) launched.add(requireNotNull(request))
        }
        for (target in listOf(icon.copy(component = "other/other.Main"), icon)) {
            val tap = tap()
            tap.confirmHomeDown()
            tap.sample(606f, 2418f)
            repeat(3) {
                tap.up(130L)
                if (tap.claim()) {
                    if (closing.matches(target, 0)) state.hold(target.component)
                    else launched.add(target.component)
                }
            }
        }
        assertEquals(listOf("other/other.Main"), launched)
        assertEquals(icon.component, state.pending)
        state.tryResume(true)
        state.onRecentsComplete(true)
        state.tryResume(false)
        assertEquals(1, launched.size)
        state.tryResume(true)
        state.tryResume(true)
        assertEquals(listOf("other/other.Main", icon.component), launched)
    }
}
