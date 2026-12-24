package net.ryuya_dev.fjhometweaks.hook

import android.content.SharedPreferences
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.PendingOldHooks
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard
import net.ryuya_dev.fjhometweaks.guard.ServerGeneration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeKitIntegrationTest {
    private val loader = checkNotNull(javaClass.classLoader)
    private val normal = ServerGeneration(2, 131659)
    private inline fun <reified T> proxy(handler: InvocationHandler): T =
        Proxy.newProxyInstance(loader, arrayOf(T::class.java), handler) as T

    private fun FjHomeTweaksModule.field(name: String) =
        javaClass.getDeclaredField(name).apply { isAccessible = true }

    // クラスローダーを取得する時点で止め、Android の起動処理を呼ばずに対象判定を検証する。
    private class HostAccepted : RuntimeException()

    private fun ready(pkg: String, first: Boolean = true) = proxy<PackageReadyParam> { _, method, _ ->
        when (method.name) {
            "getPackageName" -> pkg
            "isFirstPackage" -> first
            "getClassLoader" -> throw HostAccepted()
            else -> error("予期しないホスト参照 ${method.name}")
        }
    }

    @Test fun excludedProcessesDoNotConsumeFirstInitialization() {
        for (pkg in TweaksConfig.scopePackages) {
            var name: String? = pkg
            var isolated = false
            val module = FjHomeTweaksModule({ normal }, { name }, { isolated })
            module.onPackageReady(ready("outside.scope"))
            module.onPackageReady(ready(pkg, first = false))
            isolated = true
            module.onPackageReady(ready(pkg))
            isolated = false
            for (system in listOf("system", "system_server")) {
                name = system
                module.onPackageReady(ready(pkg))
            }
            if (pkg != TweaksConfig.MPW_PACKAGE) {
                for (other in listOf(null, "", "$pkg:screenshot")) {
                    name = other
                    module.onPackageReady(ready(pkg))
                }
            }
            name = if (pkg == TweaksConfig.MPW_PACKAGE) "$pkg:wallpaper" else pkg
            assertThrows(HostAccepted::class.java) { module.onPackageReady(ready(pkg)) }
            module.onPackageReady(ready(pkg))
        }
    }

    private fun saving(save: (Any?) -> Unit) = proxy<HotReloadingParam> { _, method, args ->
        check(method.name == "setSavedInstanceState")
        save(args[0])
    }

    private fun assertRunning(module: FjHomeTweaksModule) {
        assertFalse((module.field("health").get(module) as RuntimeHealthGuard).bypass)
        for (name in listOf("dexWorker", "healthScheduler", "guardScheduler")) {
            assertFalse((module.field(name).get(module) as ExecutorService).isShutdown)
        }
    }

    @Test fun activeHookRejectsRetirementAndRetiredHookOnlyProceeds() {
        val module = FjHomeTweaksModule { normal }
        module.field("hostClassLoader").set(module, loader)
        val gate = module.field("hotReloadGate").get(module) as HotReloadGate
        lateinit var dispatch: XposedInterface.Hooker
        val builder = proxy<XposedInterface.HookBuilder> { _, method, args ->
            check(method.name == "intercept")
            dispatch = args[0] as XposedInterface.Hooker
            proxy<XposedInterface.HookHandle> { _, _, _ -> error("現世代のフックを解除しました") }
        }
        val framework = proxy<XposedInterface> { _, method, _ ->
            check(method.name == "hook")
            builder
        }
        // 監視側の停止だけでバイパスしてしまわないよう、独立した正常状態を使う。
        val context = HookContext(framework, loader, null, RuntimeHealthGuard(), hotReloadGate = gate)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        context.intercept(String::class.java.getDeclaredMethod("isEmpty")) {
            entered.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            "hook"
        }
        val chain = proxy<XposedInterface.Chain> { _, method, _ ->
            check(method.name == "proceed")
            "original"
        }
        val inFlight = FutureTask<Any?> { dispatch.intercept(chain) }
        thread(isDaemon = true) { inFlight.run() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(module.onHotReloading(saving { error("実行中に保存しました") }))
            assertRunning(module)
            assertFalse(gate.isRetired)
        } finally {
            finish.countDown()
        }
        assertEquals("hook", inFlight.get(5, TimeUnit.SECONDS))
        var saved: List<*>? = null
        assertTrue(module.onHotReloading(saving { saved = it as List<*> }))
        assertSame(loader, saved!![0])
        assertTrue((saved!![10] as AtomicBoolean).get())
        assertTrue(gate.isRetired)
        assertEquals("original", dispatch.intercept(chain))
        assertFalse(module.onHotReloading(saving { error("同じ世代を二度保存しました") }))
    }

    @Test fun failedSaveKeepsWorkersAndRetireActionsForRetry() {
        val module = FjHomeTweaksModule { normal }
        module.field("hostClassLoader").set(module, loader)
        val gate = module.field("hotReloadGate").get(module) as HotReloadGate
        var released = 0
        gate.addRetireAction { released++ }
        val failure = IllegalStateException("保存失敗")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            module.onHotReloading(saving { throw failure })
        })
        assertRunning(module)
        assertFalse(gate.isRetired)
        assertEquals(0, released)
        assertTrue(module.onHotReloading(saving { assertNotNull(it) }))
        assertEquals(1, released)
    }

    private fun blockedModule(): FjHomeTweaksModule {
        val prefs = proxy<SharedPreferences> { _, method, _ ->
            when (method.name) {
                "getString", "registerOnSharedPreferenceChangeListener" -> null
                else -> error("予期しない設定参照 ${method.name}")
            }
        }
        val framework = proxy<XposedInterface> { _, method, _ ->
            when (method.name) {
                "log" -> null
                "getRemotePreferences" -> prefs
                else -> error("予期しない操作 ${method.name}")
            }
        }
        return FjHomeTweaksModule { null }.apply { attachFramework(framework) {} }
    }

    private fun oldHandle(unhook: () -> Unit) = proxy<XposedInterface.HookHandle> { _, method, _ ->
        check(method.name == "unhook")
        unhook()
    }

    private fun reloaded(state: Any?, vararg handles: XposedInterface.HookHandle) =
        proxy<HotReloadedParam> { _, method, _ ->
            when (method.name) {
                "getSavedInstanceState" -> state
                "getOldHookHandles" -> handles.toList()
                "getExtras" -> null
                else -> error("予期しない復元操作 ${method.name}")
            }
        }

    @Test fun missingLoaderReleasesEveryHandleEvenAfterUnhookError() {
        val module = blockedModule()
        val calls = mutableListOf<Int>()
        module.onHotReloaded(
            reloaded(
                null,
                oldHandle {
                    calls += 1
                    error("解除失敗")
                },
                oldHandle { calls += 2 },
            ),
        )
        assertEquals(listOf(1, 2), calls)
        assertEquals(0, (module.field("pendingOldHooks").get(module) as PendingOldHooks).pendingCount)
    }

    @Test fun stateAccessFailureStillReleasesOldHandles() {
        val module = blockedModule()
        var calls = 0
        val param = proxy<HotReloadedParam> { _, method, _ ->
            when (method.name) {
                "getOldHookHandles" -> listOf(oldHandle { calls++ })
                "getSavedInstanceState" -> error("引き継ぎ情報の取得失敗")
                else -> error("予期しない復元操作 ${method.name}")
            }
        }
        module.onHotReloaded(param)
        assertEquals(1, calls)
        assertEquals(0, (module.field("pendingOldHooks").get(module) as PendingOldHooks).pendingCount)
    }

    @Test fun blockedAndSuccessiveReloadsReleaseEachGenerationOnce() {
        val module = blockedModule()
        val pending = module.field("pendingOldHooks").get(module) as PendingOldHooks
        val calls = mutableListOf<Int>()
        pending.track(listOf(oldHandle { calls += 0 }))
        val state = listOf(loader, null, null, null, "", emptyList<String>(), TweaksConfig.SYSTEMUI_PACKAGE, 1L)
        for (id in 1..2) {
            module.onHotReloaded(reloaded(state, oldHandle { calls += id }))
            assertTrue((module.field("health").get(module) as RuntimeHealthGuard).vectorBlocked)
            assertNotNull(module.field("pendingInitialization").get(module))
            assertEquals(TweaksConfig.SYSTEMUI_PACKAGE, module.field("hostProcessName").get(module))
            assertEquals(0, pending.pendingCount)
        }
        assertEquals(listOf(0, 1, 2), calls)
    }

    @Test fun retirementDrainsOutstandingHandlesBeforeNextGeneration() {
        val module = FjHomeTweaksModule { normal }
        module.field("hostClassLoader").set(module, loader)
        val pending = module.field("pendingOldHooks").get(module) as PendingOldHooks
        var calls = 0
        pending.track(listOf(oldHandle { calls++ }))
        assertTrue(module.onHotReloading(saving { assertEquals(0, calls) }))
        assertEquals(1, calls)
        assertEquals(0, pending.unhookAll())
    }
}
