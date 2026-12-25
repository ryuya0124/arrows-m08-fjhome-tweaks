package net.ryuya_dev.fjhometweaks.ui

import android.content.SharedPreferences
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorServiceHolderTest {
    @Test fun forceCannotReserveUnsafeTargetOrClearAttemptHistory() {
        val attempts = VectorServiceHolder.ReloadAttempts()
        val healthy = VectorSafetyState.HEALTHY
        assertTrue(attempts.reserve("old", healthy, force = false))
        val unprivileged = VectorSafetyState.ROOT_UNAVAILABLE
        assertTrue(attempts.reserve("m08", unprivileged, force = false))
        assertFalse(attempts.reserve("m08", unprivileged, force = false))
        assertTrue(attempts.reserve("m08", unprivileged, force = true))
        for (state in listOf(VectorSafetyState.CONTAMINATED, VectorSafetyState.RESTARTED, VectorSafetyState.UNKNOWN)) {
            assertFalse(attempts.reserve("old", state, force = true))
            assertFalse(attempts.reserve("new", state, force = true))
        }
        assertFalse(attempts.reserve("old", healthy, force = false))
        assertTrue(attempts.reserve("new", healthy, force = false))
        assertTrue(attempts.reserve("old", healthy, force = true))
        attempts.failed("old")
        assertTrue(attempts.reserve("old", healthy, force = false))
    }

    @Test fun consecutiveEditsCompleteIndividuallyButOnlyLatestRenders() {
        val events = mutableListOf<String>()
        var latest = 1
        fun request(id: Int) = VectorServiceHolder.Request(
            attached = { true },
            sameService = { true },
            latest = { latest == id },
            finishAfterDetach = false,
            complete = { events += "$id:$it" },
        )
        val first = request(1)
        latest = 2
        val second = request(2)
        assertFalse(first.active())
        assertTrue(first.canEdit())
        first.deliver(true) { events += "render1" }
        assertTrue(second.canEdit())
        second.deliver(false) { events += "render2" }
        assertEquals(listOf("1:true", "render2", "2:false"), events)
    }

    @Test fun serviceReplacementReportsSkippedEditWithoutRenderingOldData() {
        val replies = mutableListOf<Boolean>()
        val request = VectorServiceHolder.Request(
            attached = { true }, sameService = { false }, latest = { true },
            finishAfterDetach = true, complete = { replies += it },
        )
        assertFalse(request.canEdit())
        request.deliver(false) { error("旧サービスの表示が残っています") }
        assertEquals(listOf(false), replies)
    }

    @Test fun detachedScreenOnlyAllowsExplicitBackgroundWritesAndNeverReceivesCallbacks() {
        for (finish in listOf(true, false)) {
            val request = VectorServiceHolder.Request(
                attached = { false }, sameService = { true }, latest = { true },
                finishAfterDetach = finish, complete = { error("切断済みの画面に通知しました") },
            )
            assertEquals(finish, request.canEdit())
            request.deliver(true) { error("切断済みの画面を更新しました") }
        }
    }

    @Test fun concurrentDeathCannotEraseReplacementEvenForEqualServices() {
        data class Service(val name: String)
        val services = VectorServiceHolder.Services<Service>()
        repeat(50) {
            val old = Service("vector")
            val next = Service("vector")
            services.bind(old)
            val ready = CountDownLatch(1)
            val death = thread {
                ready.await()
                services.disconnect(old)
            }
            ready.countDown()
            services.bind(next)
            death.join()
            assertSame(next, services.current?.service)
            assertNull(services.disconnect(old))
            assertSame(next, services.disconnect(next)?.service)
            assertNull(services.current)
        }
    }

    @Test fun callbackRetainsOnlyNumericRequestIdentity() {
        val fields = VectorServiceHolder.ReloadCallback::class.java.declaredFields.filterNot {
            Modifier.isStatic(it.modifiers)
        }
        assertEquals(listOf(VectorServiceHolder.Ticket::class.java), fields.map { it.type })
        assertTrue(VectorServiceHolder.Ticket::class.java.declaredFields.all {
            Modifier.isStatic(it.modifiers) || it.type.isPrimitive
        })
    }

    @Test fun timeoutAndDisconnectReleaseReservationsAndIgnoreLateResponse() {
        val attempts = VectorServiceHolder.ReloadAttempts()
        val ticket = VectorServiceHolder.Ticket(1L, 101, 4L)
        val pending = VectorServiceHolder.Pending("target", 7L, VectorDiagnostics.Result(VectorSafetyState.HEALTHY))
        assertTrue(attempts.track(ticket, pending, false))
        assertFalse(attempts.track(ticket, pending, true))
        assertSame(pending, attempts.finish(ticket, false))
        val retry = ticket.copy(requestId = 2L)
        assertTrue(attempts.track(retry, pending, false))
        assertNull(attempts.finish(ticket, true))
        assertFalse(attempts.track(ticket, pending, false))
        attempts.disconnect()
        assertNull(attempts.finish(retry, true))
        assertTrue(attempts.track(ticket.copy(serviceId = 5L), pending, false))
    }

    @Test fun failedEditNeverLeaksThroughOtherCommitsAndCanBeRetried() {
        val memory = mutableMapOf<String, Any>("toggle" to false, "duration" to 350)
        var succeed = false
        var commits = 0
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) {
            instance, method, args ->
            when (method.name) {
                "commit" -> { commits++; succeed }
                "putBoolean", "putInt" -> {
                    memory[args[0] as String] = args[1]
                    instance
                }
                "remove" -> { memory.remove(args[0]); instance }
                else -> error(method.name)
            }
        }
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
            _, method, _ ->
            when (method.name) {
                "getAll" -> memory
                "edit" -> editor
                else -> error(method.name)
            }
        } as SharedPreferences
        val settings = VectorServiceHolder.ConfirmedSettings(prefs)
        val original = settings.values
        assertFalse(settings.save(mapOf("duration" to 500)))
        assertEquals(500, memory["duration"])
        assertEquals(350, settings.values["duration"])
        succeed = true
        assertTrue(settings.save(mapOf("toggle" to true)))
        assertEquals(350, settings.values["duration"])
        assertEquals(false, original["toggle"])
        assertTrue(settings.save(mapOf("duration" to 500)))
        assertEquals(500, settings.values["duration"])
        succeed = false
        assertFalse(settings.save(mapOf("duration" to null)))
        assertEquals(500, settings.values["duration"])
        succeed = true
        assertTrue(settings.save(mapOf("duration" to null)))
        assertFalse(settings.values.containsKey("duration"))
        assertEquals(5, commits)
    }
}
