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

    private val state = ConcurrentCloseOpenState<String, ConcurrentOpenTasks<Task>>()
    private val handler = Handler(1)
    private val other = Handler(1)
    private val closingId = 7

    private fun appear(
        id: Int,
        now: Long = 0L,
        owner: Handler = handler,
    ): ConcurrentOpenTasks<Task>? {
        if (!state.acceptsTask(id, closingId, state.active?.opening?.id)) return null
        return state.claim(
            owner,
            now,
            start = { ConcurrentOpenTasks(Task(id, it)) },
            switch = { session, icon -> session.switchTo(Task(id, icon ?: session.opening.icon)) },
        )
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
        state.record(20) { "B" }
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
        state.record(10) { null }
        assertNull(appear(8, 10))
        state.record(10) { "B" }
        assertNull(appear(8, 1511))
        assertNull(appear(8, 1510))
        state.record(10) { "B" }
        assertEquals(Task(8, "B"), appear(8, 1510)?.opening)
    }

    @Test
    fun excludesClosingAndUnknownTasks() {
        state.record(0) { "B" }
        assertNull(appear(7))
        assertNull(appear(-1))
        assertFalse(state.acceptsTask(8, -1, null))
        assertFalse(state.isTracking(handler))
    }

    @Test
    fun switchesWithoutReplacingSessionAndHoldsOnlyItsOwnHomeFinish() {
        state.record(0) { "B" }
        val session = appear(8)!!
        assertTrue(state.isTracking(handler))
        assertFalse(state.isTracking(other))
        state.record(10) { "C" }
        assertNull(appear(9, 10, other))
        assertNull(appear(8, 10))
        assertSame(session, appear(9, 10))
        assertEquals(listOf(Task(8, "B")), session.exitingTasks)
        assertEquals(Task(9, "C"), session.opening)
        assertSame(session, appear(10, 20))
        assertEquals(listOf(Task(8, "B"), Task(9, "C")), session.exitingTasks)
        assertEquals(Task(10, "C"), session.opening)
    }

    @Test
    fun handlerEndCleansOnceAndReleasesHomeFinish() {
        state.record(0) { "B" }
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
        state.record(20) { "C" }
        val next = appear(9, 20)!!
        assertFalse(state.detach(first))
        assertSame(next, state.active)
    }

    @Test
    fun retireFinishesActiveSessionOnceAndRejectsFurtherTaps() {
        state.record(0) { "B" }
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
        state.record(10) { "C" }
        assertNull(appear(9, 10))
    }

    @Test
    fun retireWhileIdleDropsPendingIcon() {
        state.record(0) { "B" }
        state.retire { error("待機中に終了処理を呼びました") }
        assertNull(appear(8))
    }
}
