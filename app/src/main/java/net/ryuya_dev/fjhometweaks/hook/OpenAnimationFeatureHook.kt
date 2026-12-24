package net.ryuya_dev.fjhometweaks.hook

import android.app.ActivityOptions
import android.view.View
import dev.ryuya.xposedkit.HookTransaction
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import org.luckypray.dexkit.result.MethodDataList
import org.luckypray.dexkit.wrap.DexMethod

/**
 * FCNT 純正ランチャー（FjHome）で無効化されている AOSP Quickstep 標準の
 * アプリ起動アニメーション（QuickstepLaunch）を復活させるフック。
 *
 * DexKit により `ActivityOptions.makeRemoteAnimation` と `ActivityOptions.makeClipRevealAnimation`
 * の両方を呼び出すメソッドをバイトコード構造から自動特定し、戻り値型ラッパーのフィールドおよび
 * コンストラクタも型ベースで解決するため、将来の OS アップデートや R8 難読化にも耐性を持つ。
 */
class OpenAnimationFeatureHook : FjHomeFeatureHook {
    override val featureId: String = TweaksConfig.KEY_RESTORE_OPEN_ANIMATION

    override var lastUsedDexBinding = false
        private set

    private val installed = AtomicBoolean(false)
    private val captureState = ThreadLocal<CaptureState>()
    private val consecutiveErrors = AtomicInteger(0)
    @Volatile private var circuitBroken = false

    /** スレッドごとの呼び出し深さと捕捉した RemoteAnimation 版 ActivityOptions を保持する。 */
    private class CaptureState {
        var depth: Int = 0
        var capturedRemoteOptions: ActivityOptions? = null
    }

    /** 型ベースで解決した ActivityOptionsWrapper の構築メタデータ。 */
    private class WrapperBinding(
        val wrapperClass: Class<*>,
        private val optionsField: Field,
        private val callbackField: Field,
        private val constructor: Constructor<*>,
        private val optionsParamIndex: Int,
    ) {
        fun replaceOptions(originalWrapper: Any, remoteOptions: ActivityOptions): Any {
            val currentOptions = optionsField.get(originalWrapper)
            if (currentOptions === remoteOptions) return originalWrapper
            val callback = callbackField.get(originalWrapper)
            return if (optionsParamIndex == 0) {
                constructor.newInstance(remoteOptions, callback)
            } else {
                constructor.newInstance(callback, remoteOptions)
            }
        }
    }

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String>? {
        // 第 1 候補: "QuickstepLaunch" 文字列 + makeRemoteAnimation + makeClipRevealAnimation
        val primaryHits =
            bridge.findMethod {
                matcher {
                    declaredClass(FALLBACK_TRANSITION_MANAGER_CLASS)
                    paramTypes("android.view.View", "com.android.launcher3.model.data.ItemInfo")
                    addEqString("QuickstepLaunch")
                    addInvoke {
                        declaredClass(ActivityOptions::class.java)
                        name("makeRemoteAnimation")
                    }
                    addInvoke {
                        declaredClass(ActivityOptions::class.java)
                        name("makeClipRevealAnimation")
                    }
                }
            }
        var matched = selectBestCandidate(primaryHits)

        // 第 2 候補: 文字列が変更されても 2 つのフレームワーク呼び出しの組み合わせから特定
        if (matched == null) {
            val fallbackHits =
                bridge.findMethod {
                    matcher {
                        declaredClass(FALLBACK_TRANSITION_MANAGER_CLASS)
                        paramTypes("android.view.View", "com.android.launcher3.model.data.ItemInfo")
                        addInvoke {
                            declaredClass(ActivityOptions::class.java)
                            name("makeRemoteAnimation")
                        }
                        addInvoke {
                            declaredClass(ActivityOptions::class.java)
                            name("makeClipRevealAnimation")
                        }
                    }
                }
            matched = selectBestCandidate(fallbackHits)
        }

        return matched?.let { mapOf(BINDING_LAUNCH_METHOD to it.descriptor) }
    }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        if (installed.get()) return true
        val classLoader = context.classLoader
        val fromDex = resolveFromDexBinding(classLoader, dexBindings, context)
        val launchOptionsMethod = fromDex ?: resolveByFallbackReflection(classLoader)
        if (launchOptionsMethod == null) {
            context.logError("起動オプション取得メソッドを解決できませんでした")
            return false
        }

        return installResolved(context, launchOptionsMethod, findMakeRemoteAnimationMethods(), fromDex != null)
    }

    /** 解決済みの生成メソッドと起動メソッドを一組として登録する。 */
    internal fun installResolved(
        context: HookContext,
        launchOptionsMethod: Method,
        makeRemoteMethods: List<Method>,
        fromDex: Boolean,
    ): Boolean {
        val wrapperBinding = resolveWrapperBinding(launchOptionsMethod.returnType)
        if (wrapperBinding == null) {
            context.logError(
                "戻り値ラッパー型 (${launchOptionsMethod.returnType.name}) の構造を解決できませんでした",
            )
            return false
        }

        if (makeRemoteMethods.isEmpty()) {
            context.logError("ActivityOptions.makeRemoteAnimation が見つかりませんでした")
            return false
        }

        if (!installed.compareAndSet(false, true)) return true
        context.installHooks { tx ->
            tx.addCleanup { installed.set(false) }
            registerHooks(context, tx, launchOptionsMethod, makeRemoteMethods, wrapperBinding)
            val sourceLabel = if (fromDex) "dexkit" else "reflection"
            context.logInfo(
                "起動アニメーション復活フックを有効化しました (source=$sourceLabel, target=${launchOptionsMethod.declaringClass.name}#${launchOptionsMethod.name}, makeRemote=${makeRemoteMethods.size}件)",
            )
        }
        lastUsedDexBinding = fromDex
        return true
    }

    private fun registerHooks(
        context: HookContext,
        tx: HookTransaction,
        launchOptionsMethod: Method,
        makeRemoteMethods: List<Method>,
        wrapperBinding: WrapperBinding,
    ) {
        // getActivityLaunchOptions 実行中に生成される RemoteAnimation 版 ActivityOptions を捕捉
        for (makeRemoteMethod in makeRemoteMethods) {
            context.intercept(tx, makeRemoteMethod) { chain ->
                val result = chain.proceed()
                val state = captureState.get()
                if (state != null && state.depth > 0 && result is ActivityOptions) {
                    state.capturedRemoteOptions = result
                }
                result
            }
        }

        // ClipReveal へ差し替えられた戻り値を、捕捉済みの RemoteAnimation 版へ安全に差し戻す
        context.intercept(tx, launchOptionsMethod) { chain ->
            if (
                circuitBroken ||
                    !context.isEnabled(
                        TweaksConfig.KEY_RESTORE_OPEN_ANIMATION,
                        TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION,
                    )
            ) {
                return@intercept chain.proceed()
            }

            var state = captureState.get()
            val isOuterCall = state == null
            if (state == null) {
                state = CaptureState()
                captureState.set(state)
            }

            state.depth++
            val previousCaptured = state.capturedRemoteOptions
            state.capturedRemoteOptions = null

            try {
                val originalResult = chain.proceed()
                val remoteOptions = state.capturedRemoteOptions

                if (
                    !context.health.bypass &&
                        originalResult != null &&
                        remoteOptions != null &&
                        wrapperBinding.wrapperClass.isInstance(originalResult)
                ) {
                    runCatching { wrapperBinding.replaceOptions(originalResult, remoteOptions) }
                        .onSuccess { replaced ->
                            consecutiveErrors.set(0)
                            return@intercept replaced
                        }
                        .onFailure { replaceError ->
                            val errors = consecutiveErrors.incrementAndGet()
                            context.logWarn(
                                "ActivityOptionsWrapper の差し替えに失敗しました ($errors/$MAX_CONSECUTIVE_RUNTIME_ERRORS)",
                                replaceError,
                            )
                            if (errors >= MAX_CONSECUTIVE_RUNTIME_ERRORS) {
                                circuitBroken = true
                                context.logError(
                                    "連続エラー上限に達したため起動アニメーション復活フックを自動停止しました",
                                )
                            }
                        }
                }
                originalResult
            } finally {
                state.depth--
                state.capturedRemoteOptions = previousCaptured
                if (isOuterCall) {
                    captureState.remove()
                }
            }
        }
    }

    companion object {
        private const val BINDING_LAUNCH_METHOD = "launch_method"
        private const val FALLBACK_TRANSITION_MANAGER_CLASS =
            "com.android.launcher3.QuickstepTransitionManager"
        private const val FALLBACK_METHOD_NAME = "getActivityLaunchOptions"

        /** 実行時例外が連続した際に本機能のみ自動停止するサーキットブレーカー閾値 */
        private const val MAX_CONSECUTIVE_RUNTIME_ERRORS = 5

        private fun selectBestCandidate(list: MethodDataList): MethodData? =
            list.singleOrNull { it.isMethod && it.returnTypeName == "com.android.launcher3.util.ActivityOptionsWrapper" }

        private fun resolveFromDexBinding(
            classLoader: ClassLoader,
            dexBindings: Map<String, String>,
            context: HookContext,
        ): Method? {
            val descriptor = dexBindings[BINDING_LAUNCH_METHOD]?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching {
                    DexMethod(descriptor).getMethodInstance(classLoader).apply {
                        isAccessible = true
                    }.takeIf { it.declaringClass.name == FALLBACK_TRANSITION_MANAGER_CLASS &&
                        it.parameterTypes.map(Class<*>::getName) == listOf("android.view.View", "com.android.launcher3.model.data.ItemInfo")
                    }
                }
                .onFailure { error ->
                    context.logWarn(
                        "DexKit バインディングの復元に失敗したためフォールバックします: $descriptor",
                        error,
                    )
                }
                .getOrNull()
        }

        private fun resolveByFallbackReflection(classLoader: ClassLoader): Method? =
            runCatching {
                    val clazz = classLoader.loadClass(FALLBACK_TRANSITION_MANAGER_CLASS)
                    clazz.declaredMethods
                        .singleOrNull { method ->
                            method.name == FALLBACK_METHOD_NAME &&
                                method.parameterTypes.size == 2 &&
                                method.parameterTypes[0] == View::class.java &&
                                method.parameterTypes[1].name == "com.android.launcher3.model.data.ItemInfo"
                        }
                        ?.apply { isAccessible = true }
                }
                .getOrNull()

        /**
         * 戻り値ラッパー型から [ActivityOptions] フィールド・もう片方のコールバックフィールド・
         * 2 引数コンストラクタをフィールド名に一切依存せず型ベースで解決する。
         */
        private fun resolveWrapperBinding(wrapperClass: Class<*>?): WrapperBinding? {
            if (wrapperClass == null || wrapperClass == Void.TYPE || wrapperClass.isPrimitive) {
                return null
            }
            val optionsField =
                wrapperClass.declaredFields
                    .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == ActivityOptions::class.java }
                    ?.apply { isAccessible = true } ?: return null

            for (ctor in wrapperClass.declaredConstructors) {
                val params = ctor.parameterTypes
                if (params.size != 2) continue
                val (optionsIdx, otherType) =
                    when {
                        params[0] == ActivityOptions::class.java -> 0 to params[1]
                        params[1] == ActivityOptions::class.java -> 1 to params[0]
                        else -> continue
                    }
                val callbackField =
                    wrapperClass.declaredFields
                        .firstOrNull {
                            !Modifier.isStatic(it.modifiers) && it != optionsField &&
                                otherType.isAssignableFrom(it.type)
                        }
                        ?.apply { isAccessible = true } ?: continue

                ctor.isAccessible = true
                return WrapperBinding(
                    wrapperClass = wrapperClass,
                    optionsField = optionsField,
                    callbackField = callbackField,
                    constructor = ctor,
                    optionsParamIndex = optionsIdx,
                )
            }
            return null
        }

        private fun findMakeRemoteAnimationMethods(): List<Method> =
            ActivityOptions::class.java.declaredMethods
                .filter { it.name == "makeRemoteAnimation" }
                .onEach { it.isAccessible = true }
    }
}
