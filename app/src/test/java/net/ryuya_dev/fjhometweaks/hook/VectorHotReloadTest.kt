package net.ryuya_dev.fjhometweaks.hook

import android.content.SharedPreferences
import android.os.Bundle
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import java.lang.reflect.Proxy
import java.util.concurrent.ExecutorService
import net.ryuya_dev.fjhometweaks.guard.RuntimeHealthGuard
import net.ryuya_dev.fjhometweaks.guard.ServerGeneration
import net.ryuya_dev.fjhometweaks.guard.VectorBaseline
import net.ryuya_dev.fjhometweaks.guard.VectorDaemon
import net.ryuya_dev.fjhometweaks.guard.VectorReport
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyGate
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorHotReloadTest {
    private val param = object : HotReloadingParam {
        override fun getExtras(): Bundle = error("拒否時に付加情報を取得してはいけません")
        override fun setSavedInstanceState(state: Any?) = error("拒否時に引き継ぎを開始してはいけません")
    }

    @Test fun normalM08AllowsHotReloadButSharedBaselineChangeBlocksNewHost() {
        val server = ServerGeneration(2, 131659)
        val module = FjHomeTweaksModule { server }
        fun set(name: String, value: Any?) {
            module.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(module, value)
        }
        set("hostClassLoader", javaClass.classLoader)
        set("sharedServer", server.copy(elapsed = 131658))
        assertFalse(module.onHotReloading(param))
        set("sharedServer", server)
        var handedOff = false
        assertTrue(module.onHotReloading(object : HotReloadingParam {
            override fun getExtras(): Bundle = error("再読込判定に付加情報は不要")
            override fun setSavedInstanceState(state: Any?) { handedOff = state != null }
        }))
        assertTrue(handedOff)
    }

    @Test fun baselineUpdateDoesNotRepublishHealthyReportFromPreviousBoot() {
        val server = ServerGeneration(2, 131659)
        val module = FjHomeTweaksModule { server }
        val previous = VectorReport(VectorSafetyState.HEALTHY,
            VectorDaemon("12345678-1234-1234-1234-123456789abc", 100, 400),
            server.copy(elapsed = 2000), "107:312")
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
            _, _, args ->
            when (args[0]) {
                VectorSafetyGate.KEY -> previous.encode()
                VectorSafetyGate.BASELINE_KEY -> VectorBaseline(server, null, null).encode()
                else -> error("予期しない設定キー")
            }
        } as SharedPreferences
        fun field(name: String) = module.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field("observedPrefs").set(module, prefs)
        val health = field("health").get(module) as RuntimeHealthGuard
        val listener = field("safetyListener").get(module) as SharedPreferences.OnSharedPreferenceChangeListener
        listener.onSharedPreferenceChanged(prefs, VectorSafetyGate.BASELINE_KEY)
        assertFalse(health.vectorBlocked)
        listener.onSharedPreferenceChanged(prefs, VectorSafetyGate.KEY)
        assertTrue(health.vectorBlocked)
    }

    @Test fun refusalDoesNotRetireOldModuleOrWorkers() {
        var server = ServerGeneration(1, 1234)
        val module = FjHomeTweaksModule { server }
        fun field(name: String) = module.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field("hostClassLoader").set(module, javaClass.classLoader)
        val health = field("health").get(module) as RuntimeHealthGuard
        fun checkRefused() {
            assertFalse(module.onHotReloading(param))
            for (name in listOf("dexWorker", "healthScheduler", "guardScheduler")) {
                assertFalse((field(name).get(module) as ExecutorService).isShutdown)
            }
        }
        server = ServerGeneration(2, 6543)
        checkRefused()
        server = ServerGeneration(1, 1234)
        val report = VectorReport(VectorSafetyState.CONTAMINATED,
            VectorDaemon("12345678-1234-1234-1234-123456789abc", 100, 400), server, "107:312")
        field("vectorReport").set(module, report)
        checkRefused()
        assertFalse(health.bypass)
        field("vectorReport").set(module, report.copy(state = VectorSafetyState.HEALTHY))
        health.retire()
        assertTrue(health.tripped)
        checkRefused()
    }
}
