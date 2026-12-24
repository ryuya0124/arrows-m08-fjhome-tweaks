package net.ryuya_dev.fjhometweaks.hook

import android.app.ActivityOptions
import android.content.SharedPreferences
import dev.ryuya.xposedkit.AutoDeoptSession
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HookContextDeoptTest {
    private abstract class Host {
        fun target() = Unit
        fun caller() = target()
        abstract fun unimplemented()
    }

    private val loader = checkNotNull(javaClass.classLoader)

    private inline fun <reified T> proxy(handler: InvocationHandler): T =
        Proxy.newProxyInstance(loader, arrayOf(T::class.java), handler) as T

    private val deoptimized = mutableListOf<Executable>()
    private val handle = proxy<XposedInterface.HookHandle> { _, method, _ ->
        error("予期しないハンドル操作: ${method.name}")
    }
    private val builder = proxy<XposedInterface.HookBuilder> { _, method, _ ->
        check(method.name == "intercept")
        handle
    }
    private val xposed = proxy<XposedInterface> { _, method, args ->
        when (method.name) {
            "hook" -> builder
            "deoptimize" -> deoptimized.add(args[0] as Executable)
            else -> error("予期しない呼び出し: ${method.name}")
        }
    }
    private val health = RuntimeHealthGuard()
    private val session = AutoDeoptSession(xposed, loader)
    private val context = HookContext(xposed, loader, null, health, session)
    private val target = Host::class.java.getDeclaredMethod("target")
    private val frameworkMethod = String::class.java.getDeclaredMethod("isEmpty")

    @Test fun recordsHookAndDeoptimizesConcreteHostMethodsUntilClosed() {
        assertSame(handle, context.intercept(target) { it.proceed() })
        assertEquals(1, session.recordedMethodCount)
        assertEquals(
            setOf(target, Host::class.java.getDeclaredMethod("caller")),
            deoptimized.filterIsInstance<Method>().toSet(),
        )

        context.close()
        session.record(frameworkMethod)
        assertEquals(1, session.recordedMethodCount)
        assertEquals(0, session.deoptimizeSync(listOf(frameworkMethod)))
    }

    @Test fun frameworkDeoptimizationIsLimitedToHookedMethod() {
        context.intercept(frameworkMethod) { it.proceed() }
        assertEquals(listOf(frameworkMethod), deoptimized)
    }

    @Test fun bypassRecordsHookWithoutDeoptimizing() {
        health.vectorBlocked = true
        context.intercept(target) { it.proceed() }
        assertEquals(1, session.recordedMethodCount)
        assertTrue(deoptimized.isEmpty())
    }

    @Test fun latePreferencesAttachOnceRefreshImmediatelyAndStayDetachedAfterClose() {
        val key = TweaksConfig.KEY_RESTORE_OPEN_ANIMATION
        var enabled = false
        var registrations = 0
        var removals = 0
        var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
        val prefs = proxy<SharedPreferences> { _, method, args ->
            when (method.name) {
                "getAll" -> mapOf("open_duration_ms" to 500)
                "getBoolean" -> if (args[0] == key) enabled else args[1]
                "registerOnSharedPreferenceChangeListener" -> {
                    registrations++
                    listener = args[0] as SharedPreferences.OnSharedPreferenceChangeListener
                    null
                }
                "unregisterOnSharedPreferenceChangeListener" -> {
                    assertSame(listener, args[0])
                    removals++
                    null
                }
                else -> error("予期しない設定参照 ${method.name}")
            }
        }
        assertTrue(context.isEnabled(key, true))
        context.attachRemotePreferences(prefs)
        context.attachRemotePreferences(prefs)
        assertEquals(1, registrations)
        assertFalse(context.isEnabled(key, true))
        assertEquals(500, context.animationParams.openDurationMs)
        enabled = true
        checkNotNull(listener).onSharedPreferenceChanged(prefs, key)
        assertTrue(context.isEnabled(key, true))
        context.close()
        context.close()
        context.attachRemotePreferences(prefs)
        assertEquals(1, removals)
        assertEquals(1, registrations)

        val initiallyAttached = HookContext(xposed, loader, prefs, health)
        assertEquals(2, registrations)
        initiallyAttached.close()
        assertEquals(2, removals)
    }

    private class OptionsWrapper(val options: ActivityOptions, val callback: Runnable)
    private class LaunchHost {
        fun firstFactory() = Unit
        fun secondFactory() = Unit
        fun launch(): OptionsWrapper = error("登録時に起動処理を実行しました")
    }

    @Test fun openAnimationHookRollsBackInReverseOrderAndCanBeRetried() {
        val registered = mutableListOf<String>()
        val removed = mutableListOf<String>()
        var fail = true
        val framework = proxy<XposedInterface> { _, method, args ->
            when (method.name) {
                "hook" -> {
                    val name = (args[0] as Method).name
                    proxy<XposedInterface.HookBuilder> { _, operation, _ ->
                        check(operation.name == "intercept")
                        if (fail && name == "launch") error("登録失敗")
                        registered += name
                        proxy<XposedInterface.HookHandle> { _, action, _ ->
                            check(action.name == "unhook")
                            removed += name
                            null
                        }
                    }
                }
                "log" -> null
                else -> error("予期しない操作 ${method.name}")
            }
        }
        val hooks = OpenAnimationFeatureHook()
        val host = LaunchHost::class.java
        val factories = listOf(host.getDeclaredMethod("firstFactory"), host.getDeclaredMethod("secondFactory"))
        val runtime = HookContext(framework, loader, null, health)
        fun install() = hooks.installResolved(runtime, host.getDeclaredMethod("launch"), factories, fromDex = false)
        assertThrows(IllegalStateException::class.java) { install() }
        assertEquals(listOf("secondFactory", "firstFactory"), removed)
        fail = false
        assertTrue(install())
        assertTrue(install())
        assertEquals(listOf("firstFactory", "secondFactory", "firstFactory", "secondFactory", "launch"), registered)
        assertEquals(2, removed.size)
    }

    private fun trackedHandle(id: Int, released: MutableList<Int>) =
        proxy<XposedInterface.HookHandle> { _, method, _ ->
            check(method.name == "unhook")
            released += id
            null
        }

    @Test fun failedOptionalGroupRollsBackWithoutRemovingRequiredHooks() {
        val released = mutableListOf<Int>()
        context.installHooks { parent ->
            parent.addHook(trackedHandle(1, released))
            assertThrows(IllegalStateException::class.java) {
                context.installHooks(parent) { optional ->
                    optional.addHook(trackedHandle(2, released))
                    optional.addHook(trackedHandle(3, released))
                    error("任意フックが失敗しました")
                }
            }
            parent.addHook(trackedHandle(4, released))
        }
        assertEquals(listOf(3, 2), released)
    }

    @Test fun optionalRegistrationIsReversedWithParentOnFailure() {
        val released = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) {
            context.installHooks { parent ->
                parent.addHook(trackedHandle(1, released))
                context.installHooks(parent) { child ->
                    child.addHook(trackedHandle(2, released))
                    child.addHook(trackedHandle(3, released))
                }
                parent.addHook(trackedHandle(4, released))
                error("後続の必須フックが失敗しました")
            }
        }
        assertEquals(listOf(4, 3, 2, 1), released)
    }
}
