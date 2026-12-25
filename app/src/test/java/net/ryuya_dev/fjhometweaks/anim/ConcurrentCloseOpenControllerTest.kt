package net.ryuya_dev.fjhometweaks.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConcurrentCloseOpenControllerTest {
    private data class Handler(val id: Int)

    private data class Task(val id: Int, val icon: String)

    private class FakeAnimation(
        val reversible: Boolean = true,
        val completeOnReverse: Boolean = false,
        override val openingFraction: Float? = 0.5f,
    ) : ConcurrentOpeningAnimation {
        val events = mutableListOf<String>()
        private lateinit var ended: (Boolean) -> Unit

        override fun start(layer: Int, ended: (Boolean) -> Unit) {
            events += "start $layer"
            this.ended = ended
        }

        override fun reverse(startFraction: Float): Boolean {
            assertEquals(openingFraction, startFraction)
            events += "reverse"
            if (completeOnReverse) complete()
            return reversible
        }

        override fun hide() { events += "hide" }

        override fun cancel() {
            events += "cancel"
            ended(true)
        }

        override fun end() {
            events += "end"
            complete()
        }

        fun complete() = ended(false)
    }

    private inner class TestSession(var opening: Task) {
        val playback = ConcurrentOpeningPlayback(::finish)
        fun finish() {
            if (state.detach(this)) {
                playback.stop(finishOpening = true)
                finishes++
            }
        }
    }

    private var finishes = 0
    private var previousFraction: Float? = null
    private val fallbackLayers = mutableListOf<Int>()
    private val state = ConcurrentCloseOpenState<String, TestSession>()
    private val handler = Handler(1)
    private val other = Handler(1)
    private val closingId = 7

    private fun appear(
        id: Int,
        now: Long = 0L,
        owner: Handler = handler,
        animation: FakeAnimation? = FakeAnimation(),
    ): TestSession? {
        if (!state.acceptsTask(id, closingId, state.active?.opening?.id)) return null
        val session = state.claim(
            owner,
            now,
            start = { TestSession(Task(id, it)) },
            switch = { active, icon -> active.opening = Task(id, icon ?: active.opening.icon) },
        ) ?: return null
        session.playback.start(animation, { _, _, fraction -> previousFraction = fraction }, fallbackLayers::add)
        return session
    }

    @Test
    fun delayedEndFromOtherHandlerKeepsCurrentTouchAndSession() {
        state.record(handler, 100L) { "A" }
        val session = checkNotNull(appear(8, now = 120L))
        state.noteClosingIconTouchDown(140L)
        state.onHandlerEnded(other) { error("別のハンドラーから終了されました") }
        assertSame(session, state.active)
        assertTrue(state.isTracking(handler))
        assertEquals(140L, state.closingIconTouchedAt)
        state.onHandlerEnded(handler) { assertSame(session, it) }
        assertNull(state.closingIconTouchedAt)
        assertNull(state.active)
    }

    @Test
    fun reverseOpenFractionPreservesSwitchPositionAndReachesIcon() {
        for (start in listOf(0.006f, 0.25f, 0.7f, 1f)) {
            assertEquals(start, reverseOpenFraction(start, start), 0f)
            assertEquals(start * 0.125f, reverseOpenFraction(start / 2f, start), 0f)
            assertEquals(0f, reverseOpenFraction(0f, start), 0f)
        }
    }

    @Test
    fun reverseOpenFractionClampsOutsideRangeAndHandlesNonPositiveStart() {
        assertEquals(0.4f, reverseOpenFraction(1f, 0.4f), 0f)
        assertEquals(0f, reverseOpenFraction(-1f, 0.4f), 0f)
        assertEquals(0f, reverseOpenFraction(0.5f, 0f), 0f)
        assertEquals(0f, reverseOpenFraction(0.5f, -0.4f), 0f)
    }

    @Test
    fun reverseOpenDurationScalesWithSwitchPositionAndClampsOutsideRange() {
        assertEquals(160L, reverseOpenDurationMs(-0.5f))
        assertEquals(160L, reverseOpenDurationMs(0f))
        assertEquals(197L, reverseOpenDurationMs(0.31f))
        assertEquals(220L, reverseOpenDurationMs(0.5f))
        assertEquals(280L, reverseOpenDurationMs(1f))
        assertEquals(280L, reverseOpenDurationMs(1.5f))
    }

    @Test
    fun switchAtIconThresholdHidesAndCancelsWithoutReversing() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation(openingFraction = 0.005f)
        appear(8, animation = b)
        val c = FakeAnimation(openingFraction = 0.006f)
        appear(9, animation = c)
        assertEquals(0.005f, previousFraction)
        assertEquals(listOf("start 1000", "hide", "cancel"), b.events)
        appear(10)
        assertEquals(0.006f, previousFraction)
        assertEquals(listOf("start 1001", "reverse"), c.events)
    }

    @Test
    fun closingIconTouchAllowsLaunchThroughEightHundredMilliseconds() {
        assertFalse(state.hasActiveSession())
        assertFalse(state.shouldBypassResumedCheck(0))
        state.noteClosingIconTouchDown(0)
        assertTrue(state.shouldBypassResumedCheck(0))
        assertTrue(state.shouldBypassResumedCheck(800))
        assertFalse(state.shouldBypassResumedCheck(801))
        state.noteClosingIconTouchDown(900)
        assertTrue(state.shouldBypassResumedCheck(1700))
        assertFalse(state.shouldBypassResumedCheck(1701))
    }

    @Test
    fun activeSessionAllowsLaunchAfterTouchExpiresUntilHandlerEnds() {
        state.noteClosingIconTouchDown(10)
        state.record(handler, 20) { "B" }
        appear(8, 20)
        assertTrue(state.hasActiveSession())
        assertTrue(state.shouldBypassResumedCheck(811))
        state.noteClosingIconTouchDown(820)
        state.onHandlerEnded(handler) {}
        assertFalse(state.hasActiveSession())
        assertFalse(state.shouldBypassResumedCheck(821))
    }

    @Test
    fun handlerEndClearsTouchBeforeSessionStarts() {
        state.noteClosingIconTouchDown(0)
        state.onHandlerEnded(handler) { error("待機中に終了処理を呼びました") }
        assertFalse(state.shouldBypassResumedCheck(1))
    }

    @Test
    fun retiringClearsTouchAndRejectsNewTouch() {
        state.noteClosingIconTouchDown(0)
        state.retire { error("待機中に終了処理を呼びました") }
        assertFalse(state.shouldBypassResumedCheck(1))
        state.noteClosingIconTouchDown(2)
        assertFalse(state.shouldBypassResumedCheck(2))
    }

    @Test
    fun requiresLiveRecentIcon() {
        assertNull(appear(8))
        state.record(handler, 10) { null }
        assertNull(appear(8, 10))
        state.record(handler, 10) { "B" }
        assertNull(appear(8, 1511))
        assertNull(appear(8, 1510))
        state.record(handler, 10) { "B" }
        assertEquals(Task(8, "B"), appear(8, 1510)?.opening)
    }

    @Test
    fun excludesClosingAndUnknownTasks() {
        state.record(handler, 0) { "B" }
        assertNull(appear(7))
        assertNull(appear(-1))
        assertFalse(state.acceptsTask(8, -1, null))
        assertFalse(state.isTracking(handler))
    }

    @Test
    fun switchesWithoutReplacingSessionAndHoldsOnlyItsOwnHomeFinish() {
        state.record(handler, 0) { "B" }
        val session = appear(8)!!
        assertTrue(state.isTracking(handler))
        assertFalse(state.isTracking(other))
        state.record(handler, 10) { "C" }
        assertNull(appear(9, 10, other))
        assertNull(appear(8, 10))
        assertSame(session, appear(9, 10))
        assertEquals(Task(9, "C"), session.opening)
        assertSame(session, appear(10, 20))
        assertEquals(Task(10, "C"), session.opening)
    }

    @Test
    fun trackingSurvivesRepeatedSwitchesUntilOwnerAbortsLatestTaskOnce() {
        state.record(handler, 0) { "B" }
        val first = FakeAnimation()
        val session = appear(8, animation = first)!!
        val second = FakeAnimation()
        val latest = FakeAnimation()
        state.record(handler, 100) { "C" }
        assertSame(session, appear(9, 100, animation = second))
        first.complete()
        assertTrue(state.isTracking(handler))
        state.onHandlerEnded(other) { error("別のハンドラーが起動を中断しました") }
        state.record(handler, 200) { "D" }
        assertSame(session, appear(10, 200, animation = latest))
        assertTrue(state.isTracking(handler))
        val aborted = mutableListOf<Int>()
        repeat(2) {
            state.onHandlerEnded(handler) {
                aborted += it.opening.id
                it.playback.stop(finishOpening = false)
            }
        }
        assertEquals(listOf(10), aborted)
        assertFalse(state.isTracking(handler))
        assertEquals(listOf("start 1001", "reverse", "hide", "cancel"), second.events)
        assertEquals(listOf("start 1002", "cancel"), latest.events)
        latest.complete()
        assertEquals(0, finishes)
    }

    @Test
    fun handlerEndCleansOnceAndReleasesHomeFinish() {
        state.record(handler, 0) { "B" }
        val first = appear(8)!!
        state.onHandlerEnded(other) { error("別のハンドラーが終了処理を呼びました") }
        var cleanups = 0
        repeat(2) {
            state.onHandlerEnded(handler) {
                assertSame(first, it)
                assertFalse(state.isTracking(handler))
                cleanups++
            }
        }
        assertEquals(1, cleanups)
        assertNull(state.active)
        assertNull(appear(9))
        state.record(handler, 20) { "C" }
        val next = appear(9, 20)!!
        assertFalse(state.detach(first))
        assertSame(next, state.active)
    }

    @Test
    fun retireFinishesActiveSessionOnceAndRejectsFurtherTaps() {
        state.record(handler, 0) { "B" }
        val session = appear(8)!!
        var finishes = 0
        repeat(2) {
            state.retire {
                assertSame(session, it)
                assertTrue(state.detach(it))
                state.onHandlerEnded(handler) { error("終了済みのセッションを破棄しました") }
                finishes++
            }
        }
        assertEquals(1, finishes)
        assertFalse(state.isTracking(handler))
        assertFalse(state.detach(session))
        state.record(handler, 10) { "C" }
        assertNull(appear(9, 10))
    }

    @Test
    fun nativeCompletionFinishesLatestTaskOnce() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation()
        val session = appear(8, animation = b)!!
        assertEquals(listOf("start 1000"), b.events)
        assertEquals(0, finishes)
        b.complete()
        b.complete()
        session.finish()
        assertEquals(1, finishes)
        assertFalse(state.isTracking(handler))
    }

    @Test
    fun switchReversesPreviousAndOnlyLatestCompletionFinishes() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation()
        val c = FakeAnimation()
        appear(8, animation = b)
        state.record(handler, 10) { "C" }
        appear(9, 10, animation = c)
        assertEquals(listOf("start 1000", "reverse"), b.events)
        assertEquals(listOf("start 1001"), c.events)
        b.complete()
        assertEquals("hide", b.events.last())
        assertEquals(0, finishes)
        c.complete()
        assertEquals(1, finishes)
    }

    @Test
    fun latestCompletionCancelsEveryUnfinishedExit() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation()
        val c = FakeAnimation()
        val d = FakeAnimation()
        appear(8, animation = b)
        appear(9, animation = c)
        appear(10, animation = d)
        assertEquals(listOf("start 1002"), d.events)
        d.complete()
        assertEquals(listOf("start 1000", "reverse", "hide", "cancel"), b.events)
        assertEquals(listOf("start 1001", "reverse", "hide", "cancel"), c.events)
        assertEquals(1, finishes)
    }

    @Test
    fun synchronousReverseCompletionCannotFinishNewOpening() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation(completeOnReverse = true)
        val c = FakeAnimation()
        appear(8, animation = b)
        appear(9, animation = c)
        assertEquals(listOf("start 1000", "reverse", "hide"), b.events)
        assertEquals(0, finishes)
        c.complete()
        assertEquals(1, finishes)
    }

    @Test
    fun failedReverseHidesAndCancelsPrevious() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation(reversible = false)
        val c = FakeAnimation()
        appear(8, animation = b)
        appear(9, animation = c)
        assertEquals(listOf("start 1000", "reverse", "hide", "cancel"), b.events)
        assertEquals(0, finishes)
        c.complete()
        assertEquals(1, finishes)
    }

    @Test
    fun externalEndCancelsAllWithoutFinishingToApp() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation()
        val c = FakeAnimation()
        appear(8, animation = b)
        appear(9, animation = c)
        state.onHandlerEnded(handler) { it.playback.stop(finishOpening = false) }
        assertEquals(listOf("start 1000", "reverse", "hide", "cancel"), b.events)
        assertEquals(listOf("start 1001", "cancel"), c.events)
        c.complete()
        assertEquals(0, finishes)
    }

    @Test
    fun retireEndsLatestAndCancelsExitBeforeFinishing() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation()
        val c = FakeAnimation()
        appear(8, animation = b)
        val session = appear(9, animation = c)!!
        state.retire { it.finish() }
        session.finish()
        assertEquals(listOf("start 1000", "reverse", "hide", "cancel"), b.events)
        assertEquals(listOf("start 1001", "end"), c.events)
        assertEquals(1, finishes)
    }

    @Test
    fun cancelledOpeningWaitsForWatchdog() {
        state.record(handler, 0) { "B" }
        val b = FakeAnimation()
        val session = appear(8, animation = b)!!
        b.cancel()
        assertEquals(0, finishes)
        session.finish()
        assertEquals(listOf("start 1000", "cancel"), b.events)
        assertEquals(1, finishes)
    }

    @Test
    fun missingNativeAnimatorShowsFallbackAndReleasesPrevious() {
        state.record(handler, 0) { "B" }
        appear(8, animation = null)
        assertEquals(listOf(1000), fallbackLayers)
        assertEquals(1, finishes)
        state.record(handler, 10) { "C" }
        val c = FakeAnimation()
        appear(9, 10, animation = c)
        appear(10, 10, animation = null)
        assertEquals(listOf(1000, 1001), fallbackLayers)
        assertEquals(listOf("start 1000", "reverse", "hide", "cancel"), c.events)
        assertEquals(2, finishes)
    }

    @Test
    fun retireWhileIdleDropsPendingIcon() {
        state.record(handler, 0) { "B" }
        state.retire { error("待機中に終了処理を呼びました") }
        assertNull(appear(8))
    }

    @Test fun reverseFailureEndsSessionOnceAndTemporaryStopAllowsRestart() {
        state.record(handler, 0) { "B" }
        val previous = FakeAnimation()
        val latest = FakeAnimation()
        appear(8, animation = previous)
        val session = appear(9, animation = latest)!!
        repeat(2) {
            updateReverseFrame({ error("進行度を更新できませんでした") }) { session.finish() }
        }
        assertEquals(1, finishes)
        assertEquals("cancel", previous.events.last())
        assertEquals("end", latest.events.last())
        state.record(handler, 1) { "C" }
        state.suspendSessions { it.finish() }
        assertNull(appear(10, 2))
        state.record(handler, 3) { "D" }
        assertEquals(Task(10, "D"), appear(10, 4)?.opening)
    }

    @Test fun endedOrInvalidatedGestureCannotDonatePendingIconWithinTimeout() {
        state.record(handler, 100) { error("終了後にアイコンを解決しました") }
        state.onHandlerEnded(handler) { error("未開始のセッションです") }
        assertNull(appear(8, 101, other))
        assertNull(appear(8, 102, handler))
        state.record(handler, 110) { "B" }
        state.discardPending(handler)
        assertNull(appear(8, 111))
    }

    @Test fun anotherHandlerCannotClaimOrDiscardCurrentTap() {
        state.record(handler, 100) { "B" }
        assertNull(appear(8, 101, other))
        state.onHandlerEnded(other) { error("未開始のセッションです") }
        assertEquals(Task(8, "B"), appear(8, 102)?.opening)
    }
}
