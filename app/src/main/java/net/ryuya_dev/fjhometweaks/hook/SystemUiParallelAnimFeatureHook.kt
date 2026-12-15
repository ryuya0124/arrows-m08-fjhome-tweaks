package net.ryuya_dev.fjhometweaks.hook

import android.app.ActivityManager
import android.os.IBinder
import android.util.ArrayMap
import android.view.SurfaceControl
import android.window.RemoteTransition
import android.window.TransitionInfo
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import net.ryuya_dev.fjhometweaks.anim.isHomeTask
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class SystemUiParallelAnimFeatureHook : FjHomeFeatureHook {
    override val featureId = "systemui_parallel_anim"

    override var lastUsedDexBinding = false
        private set

    private companion object {
        const val HANDLER_CLASS = "com.android.wm.shell.transition.RemoteTransitionHandler"
        const val RECENTS_HANDLER = "com.android.wm.shell.recents.RecentsTransitionHandler"
        const val FINISH_CALLBACK = "com.android.wm.shell.transition.Transitions\$TransitionFinishCallback"
    }

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String> = buildMap {
        bridge.findMethod {
            matcher {
                addEqString("ro.config.enable_parallel_anim")
                returnType("boolean")
                paramCount(0)
            }
        }.singleOrNull()?.let { put("support_method", it.descriptor) }

        bridge.findMethod {
            matcher {
                returnType("boolean")
                paramTypes(
                    "android.os.IBinder",
                    "android.window.TransitionInfo",
                    "android.view.SurfaceControl\$Transaction",
                    "android.view.SurfaceControl\$Transaction",
                    FINISH_CALLBACK,
                )
                addInvoke {
                    declaredClass(RemoteTransition::class.java)
                    name("getRecentsAnimationRunner")
                }
                declaredClass(HANDLER_CLASS)
            }
        }.singleOrNull()?.let { put("start_method", it.descriptor) }
    }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        val loader = context.classLoader
        fun resolveMethod(key: String) = dexBindings[key]?.let {
            runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull()
        }
        fun isEnabled() = TweaksConfig.parallelAnimationEnabled(context::isEnabled)

        val dexSupport = resolveMethod("support_method")
        val dexStart = resolveMethod("start_method")
        lastUsedDexBinding = dexSupport != null && dexStart != null
        val support = dexSupport
            ?: loader.loadClass("com.android.wm.shell.transition.TransitionAnimationHelper")
                .getDeclaredMethod("supportParallelAnimation")
        val supportField = runCatching {
            val supportFields = support.declaringClass.declaredFields.filter {
                Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaObjectType
            }
            (supportFields.firstOrNull { it.name == "sSupportParallelAnimation" }
                ?: supportFields.singleOrNull())?.apply { isAccessible = true }
        }.getOrNull()
        if (supportField == null) context.logWarn("並列アニメーションのキャッシュを特定できませんでした")

        fun syncSupport() = isEnabled().also { enabled ->
            supportField?.let { runCatching { it.set(null, enabled) } }
        }
        syncSupport()
        context.xposed.hook(support).intercept { syncSupport() }

        runCatching { installBridge(context, dexStart, ::syncSupport) }
            .onFailure { context.logWarn("並列起動のブリッジ復元を登録できませんでした", it) }
        runCatching { installFinishRollback(context, ::isEnabled) }
            .onFailure { context.logWarn("並列起動のホーム復帰フックを登録できませんでした", it) }
        context.logInfo("SystemUI の並列アニメーションフックを有効化しました ($support)")
        return true
    }

    private fun installBridge(context: HookContext, dexStart: Method?, syncSupport: () -> Boolean) {
        val loader = context.classLoader
        val start = dexStart
            ?: loader.loadClass(HANDLER_CLASS).getDeclaredMethod(
                "startAnimation",
                IBinder::class.java,
                TransitionInfo::class.java,
                SurfaceControl.Transaction::class.java,
                SurfaceControl.Transaction::class.java,
                loader.loadClass(FINISH_CALLBACK),
            )
        val mapFields = start.declaringClass.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && ArrayMap::class.java.isAssignableFrom(it.type)
        }
        val requestedRemotes = (mapFields.firstOrNull { it.name == "mRequestedRemotes" }
            ?: mapFields.singleOrNull())?.apply { isAccessible = true }
        if (requestedRemotes == null) {
            context.logWarn("リモート遷移のマップを特定できないためブリッジ復元を省略します")
            return
        }
        context.xposed.hook(start).intercept { chain ->
            runCatching {
                if (!syncSupport()) return@runCatching
                val token = chain.args.firstOrNull() as? IBinder ?: return@runCatching
                val handler = chain.thisObject ?: return@runCatching
                val remotes = requestedRemotes.get(handler) as? ArrayMap<*, *>
                    ?: return@runCatching
                val remote = remotes[token] as? RemoteTransition
                if (remote?.debugName == "QuickstepLaunch" && remote.recentsAnimationRunner == null) {
                    ParallelTransitionBridge.queryRecentsRunner(remote)?.let { runner ->
                        remote.setRecentsAnimationRunner(runner)
                        context.logInfo("PARALLEL_BRIDGE_RESTORED token=$token")
                    }
                }
            }.onFailure { context.logWarn("並列起動を準備できないため純正の遷移処理を続行します", it) }
            chain.proceed()
        }
    }

    private fun installFinishRollback(context: HookContext, isEnabled: () -> Boolean) {
        val loader = context.classLoader
        val controller = loader.loadClass("${RECENTS_HANDLER}\$RecentsController")
        val boolean = Boolean::class.javaPrimitiveType!!
        val finish = runCatching {
            controller.getDeclaredMethod(
                "finishInner",
                boolean,
                boolean,
                loader.loadClass("com.android.internal.os.IResultReceiver"),
                String::class.java,
            )
        }.getOrElse {
            controller.declaredMethods.single { method ->
                val types = method.parameterTypes
                method.name == "finishInner" && types.size == 4 &&
                    types[0] == boolean && types[1] == boolean && types[3] == String::class.java
            }
        }
        val taskState = loader.loadClass("${RECENTS_HANDLER}\$TaskState")
        val rollback = RecentsFinishRollback(controller, taskState) { info ->
            (info as? ActivityManager.RunningTaskInfo)?.let { isHomeTask(it, includeRecents = true) }
        }
        context.xposed.hook(finish).intercept { chain ->
            val controllerObj = chain.thisObject ?: return@intercept chain.proceed()
            if (isEnabled()) {
                runCatching {
                    val toHome = chain.args.firstOrNull() as? Boolean ?: return@runCatching
                    rollback.normalize(controllerObj, toHome) { moved, remaining ->
                        context.logInfo(
                            "PARALLEL_FINISH_ROLLBACK_NORMALIZED moved=$moved remaining=$remaining"
                        )
                    }
                }.onFailure { context.logWarn("並列起動のホーム復帰を調整できませんでした", it) }
            }
            chain.proceed()
        }
    }
}
