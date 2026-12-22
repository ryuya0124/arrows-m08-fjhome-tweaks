package net.ryuya_dev.fjhometweaks.hook

import dev.ryuya.xposedkit.AutoDeoptSession
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
}
