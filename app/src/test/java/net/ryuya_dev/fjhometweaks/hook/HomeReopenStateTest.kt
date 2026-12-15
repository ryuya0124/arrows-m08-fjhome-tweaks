package net.ryuya_dev.fjhometweaks.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeReopenStateTest {
    private val icon = LauncherIcon("example/example.Main", 10)
    private val task = ClosingTask.resolve(7922, 7922, 7922, icon)!!
    private val launched = mutableListOf<String>()
    private val dropped = mutableListOf<String>()
    private val state = HomeReopenState<String>(task) { request, replay, reason ->
        if (replay) launched.add(requireNotNull(request)) else dropped.add(reason)
    }

    @Test fun requiresComponentUserAndApplicationType() {
        assertTrue(task.matches(icon, 0))
        assertFalse(task.matches(icon.copy(component = "example/example.Second"), 0))
        assertFalse(task.matches(icon.copy(userId = 0), 0))
        assertFalse(task.matches(null, 0))
        assertFalse(task.matches(icon, 6))
        assertFalse(task.matches(icon, 7))
    }

    @Test fun settingsMatchesOnlyTheOriginalLauncherAlias() {
        val destination = LauncherIcon("com.android.settings/com.android.settings.homepage.SettingsHomepageActivity", 0)
        val source = destination.copy(component = "com.android.settings/com.android.settings.Settings")
        val settings = ClosingTask.resolve(7922, 7922, 7922, destination, source.component)!!
        assertTrue(settings.matches(source, 0))
        assertFalse(settings.matches(destination, 0))
        assertFalse(settings.matches(source.copy(component = "com.android.settings/com.android.settings.Other"), 0))
        assertFalse(settings.matches(source.copy(userId = 10), 0))
    }

    @Test fun rejectsInconsistentTaskIdentityEvenForTheSameIcon() {
        assertTrue(task.matches(icon, 0, 7922))
        assertFalse(task.matches(icon, 0, 7923))
        assertFalse(task.matches(icon, 0, -1))
        assertNull(ClosingTask.resolve(7922, 7923, 7922, icon))
        assertNull(ClosingTask.resolve(7922, 7922, 7923, icon))
        assertNull(ClosingTask.resolve(-1, -1, -1, icon))
        assertNull(ClosingTask.resolve(1, 1, 1, null))
        assertNull(ClosingTask.resolve(1, 1, 1, icon.copy(userId = -1)))
    }

    @Test fun onlyLatestTapLaunchesAfterBothSignals() {
        assertNull(state.hold("first"))
        assertEquals("first", state.hold("second"))
        state.tryResume(true)
        assertTrue(launched.isEmpty())
        state.onRecentsComplete(true)
        state.onHandlerInvalidated()
        state.tryResume(false)
        assertTrue(launched.isEmpty())
        assertEquals("second", state.hold("last"))
        state.tryResume(true)
        state.tryResume(true)
        state.onRecentsComplete(true)
        state.cancel("timeout")
        assertEquals(listOf("last"), launched)
        assertNull(state.pending)
        assertTrue(dropped.isEmpty())
    }

    @Test fun completionWaitsForHomeResume() {
        state.hold("tap")
        state.onRecentsComplete(true)
        state.tryResume(false)
        assertEquals("tap", state.pending)
        assertTrue(launched.isEmpty())
        state.tryResume(true)
        assertEquals(listOf("tap"), launched)
    }

    @Test fun anotherTaskCancelsEvenBetweenCompletionAndPostedReplay() {
        state.hold("tap")
        state.onOpeningTask(7922)
        assertEquals("tap", state.pending)
        state.onRecentsComplete(true)
        state.onOpeningTask(7923)
        state.tryResume(true)
        assertEquals(listOf("other-task"), dropped)
        assertNull(state.pending)
        assertTrue(launched.isEmpty())
    }

    @Test fun invalidationBeforeSystemResponseDiscardsRequest() {
        state.hold("tap")
        state.onHandlerInvalidated()
        state.onRecentsComplete(true)
        state.tryResume(true)
        assertEquals(listOf("invalidated"), dropped)
        assertNull(state.pending)
        assertTrue(launched.isEmpty())
    }

    @Test fun finishingToAppNeverRelaunches() {
        state.hold("tap")
        state.onRecentsComplete(false)
        state.tryResume(true)
        assertEquals(listOf("to-app"), dropped)
        assertNull(state.pending)
        assertTrue(launched.isEmpty())
    }

    @Test fun cancellationReleasesCallbacksOnceAndLateSignalsAreIgnored() {
        for (reason in listOf("retire", "timeout", "detached", "canceled", "health-stopped",
            "vector-blocked", "other-launch", "new-gesture")) {
            for (completed in listOf(false, true)) {
                val releases = mutableListOf<Triple<String?, Boolean, String>>()
                val session = HomeReopenState<String>(task) { request, replay, why ->
                    releases.add(Triple(request, replay, why))
                }
                session.hold("tap")
                if (completed) session.onRecentsComplete(true)
                session.cancel(reason)
                session.cancel("timeout")
                session.onRecentsComplete(true)
                session.tryResume(true)
                assertNull(session.pending)
                assertEquals(listOf(Triple("tap", false, reason)), releases)
            }
        }
    }

    @Test fun callbacksCannotReenterAnAlreadyConsumedLaunch() {
        lateinit var session: HomeReopenState<String>
        var count = 0
        session = HomeReopenState(task) { _, _, _ ->
            assertNull(session.pending)
            count++
            session.tryResume(true)
            session.cancel("retire")
        }
        session.hold("tap")
        session.onRecentsComplete(true)
        session.tryResume(true)
        assertEquals(1, count)
    }
}
