package net.ryuya_dev.fjhometweaks.hook

import android.app.ActivityManager
import android.content.Intent
import android.os.IBinder
import android.util.ArrayMap
import android.view.SurfaceControl
import android.window.RemoteTransition
import android.window.TransitionInfo
import java.lang.reflect.Modifier
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class SystemUiParallelAnimFeatureHook : FjHomeFeatureHook {
    override val featureId = "systemui_parallel_anim"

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
        fun isEnabled() = context.isEnabled(
            TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION,
            TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION,
        )

        val support = resolveMethod("support_method")
            ?: loader.loadClass("com.android.wm.shell.transition.TransitionAnimationHelper")
                .getDeclaredMethod("supportParallelAnimation")
        val supportFields = support.declaringClass.declaredFields.filter {
            Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaObjectType
        }
        val supportField = (supportFields.firstOrNull { it.name == "sSupportParallelAnimation" }
            ?: supportFields.first()).apply { isAccessible = true }

        val start = resolveMethod("start_method")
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
            ?: mapFields.first()).apply { isAccessible = true }

        // インライン化された呼び出し元も同じ設定を参照するよう、純正のキャッシュを更新する。
        supportField.set(null, isEnabled())
        context.xposed.hook(support).intercept { isEnabled() }
        context.xposed.hook(start).intercept { chain ->
            runCatching {
                val enabled = isEnabled()
                supportField.set(null, enabled)
                if (enabled) {
                    val token = chain.args[0] as IBinder
                    val remotes = requestedRemotes.get(chain.thisObject) as ArrayMap<*, *>
                    val remote = remotes[token] as? RemoteTransition
                    if (remote?.debugName == "QuickstepLaunch" && remote.recentsAnimationRunner == null) {
                        ParallelTransitionBridge.queryRecentsRunner(remote)?.let { runner ->
                            remote.setRecentsAnimationRunner(runner)
                            context.logInfo("PARALLEL_BRIDGE_RESTORED token=$token")
                        }
                    }
                }
            }.onFailure { context.logWarn("並列起動を準備できないため純正の遷移処理を続行します", it) }
            chain.proceed()
        }
        context.logInfo("SystemUI の並列アニメーションフックを有効化しました ($support, $start)")
        runCatching { installFinishRollback(context, ::isEnabled) }
            .onFailure { context.logWarn("並列起動のホーム復帰フックを登録できませんでした", it) }
        return true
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
        val topActivityType = runCatching {
            ActivityManager.RunningTaskInfo::class.java.getField("topActivityType")
        }.getOrNull()
        val taskState = loader.loadClass("${RECENTS_HANDLER}\$TaskState")
        val rollback = RecentsFinishRollback(controller, taskState) { info ->
            val task = info as ActivityManager.RunningTaskInfo
            when (topActivityType?.getInt(task)) {
                2, 3 -> true // ホームと履歴画面は復帰先として残す。
                else -> task.baseActivity?.packageName == TweaksConfig.TARGET_PACKAGE ||
                    task.baseIntent?.hasCategory(Intent.CATEGORY_HOME) == true
            }
        }
        context.xposed.hook(finish).intercept { chain ->
            if (isEnabled()) {
                runCatching {
                    val toHome = chain.args[0] as Boolean
                    rollback.normalize(chain.thisObject!!, toHome) { moved, remaining ->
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
