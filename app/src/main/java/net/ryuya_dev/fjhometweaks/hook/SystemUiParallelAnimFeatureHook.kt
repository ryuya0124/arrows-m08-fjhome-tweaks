package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class SystemUiParallelAnimFeatureHook : FjHomeFeatureHook {
    override val featureId = "systemui_parallel_anim"

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String>? =
        bridge
            .findMethod {
                matcher {
                    addEqString("ro.config.enable_parallel_anim")
                    returnType("boolean")
                    paramCount(0)
                }
            }
            .singleOrNull()
            ?.let { mapOf("support_method" to it.descriptor) }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        val method =
            dexBindings["support_method"]?.let {
                runCatching { DexMethod(it).getMethodInstance(context.classLoader) }.getOrNull()
            }
                ?: context.classLoader
                    .loadClass("com.android.wm.shell.transition.TransitionAnimationHelper")
                    .getDeclaredMethod("supportParallelAnimation")
        context.xposed.hook(method).intercept { chain ->
            if (
                context.isEnabled(
                    TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION,
                    TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION,
                )
            ) {
                true
            } else {
                chain.proceed()
            }
        }
        context.logInfo("SystemUI の並列アニメーションフックを有効化しました ($method)")
        return true
    }
}
