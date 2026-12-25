package net.ryuya_dev.fjhometweaks.hook

import android.app.ActivityManager
import android.os.IBinder
import android.util.ArrayMap
import android.view.SurfaceControl
import android.window.IRecentsAnimationRunner
import android.window.RemoteTransition
import android.window.TransitionInfo
import dev.ryuya.xposedkit.HookTransaction
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import net.ryuya_dev.fjhometweaks.anim.TaskKind
import net.ryuya_dev.fjhometweaks.anim.taskKind
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class SystemUiParallelAnimFeatureHook : FjHomeFeatureHook {
    override val featureId = "systemui_parallel_anim"

    override var lastUsedDexBinding = false
        private set

    private val sessions = WeakHashMap<IBinder, WeakReference<IBinder>>()
    private var suspended = false
    private var restoreSupport: (() -> Unit)? = null
    private var updateSupport: (() -> Boolean)? = null

    @Synchronized
    fun restore() {
        suspended = true
        sessions.clear()
        restoreSupport?.invoke()
    }

    @Synchronized
    fun resume() {
        if (!suspended) return
        suspended = false
        updateSupport?.invoke()
    }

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
                Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers) &&
                    (it.type == Boolean::class.javaObjectType || it.type == Boolean::class.javaPrimitiveType)
            }
            (supportFields.firstOrNull { it.name == "sSupportParallelAnimation" }
                ?: supportFields.singleOrNull { it.type == Boolean::class.javaObjectType })?.apply { isAccessible = true }
        }.getOrNull()
        if (supportField == null) context.logWarn("並列アニメーションのキャッシュを特定できませんでした")

        val cache = supportField?.let { field ->
            ReversibleFlag({ field.get(null) as Boolean? }, { field.set(null, it) })
        }
        fun syncSupport(): Boolean = synchronized(this) {
            if (suspended || context.health.bypass || restoreSupport == null) return false
            val enabled = isEnabled()
            runCatching { cache?.set(enabled) }
            enabled
        }
        context.installHooks { tx ->
            tx.addCleanup {
                synchronized(this) {
                    restore()
                    restoreSupport = null
                    updateSupport = null
                }
            }
            synchronized(this) {
                suspended = context.health.bypass
                // 登録直後に別スレッドがキャッシュを更新しても元値を戻せるようにする。
                restoreSupport = {
                    runCatching { cache?.restore() }
                        .onFailure { context.logWarn("並列アニメーションの元値を復元できませんでした", it) }
                }
            }
            context.intercept(tx, support) { chain ->
                val enabled = syncSupport()
                if (context.health.bypass) chain.proceed() else enabled
            }
            synchronized(this) {
                updateSupport = ::syncSupport
                syncSupport()
            }

            runCatching { installBridge(context, tx, dexStart, ::syncSupport) }
                .onFailure { context.logWarn("並列起動のブリッジ復元を登録できませんでした", it) }
            runCatching { installFinishRollback(context, tx, ::isEnabled) }
                .onFailure { context.logWarn("並列起動のホーム復帰フックを登録できませんでした", it) }
            context.logInfo("SystemUI の並列アニメーションフックを有効化しました ($support)")
        }
        return true
    }

    private fun installBridge(
        context: HookContext,
        parent: HookTransaction,
        dexStart: Method?,
        syncSupport: () -> Boolean,
    ) = context.installHooks(parent) { tx ->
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
            return@installHooks
        }
        context.intercept(tx, start) { chain ->
            runCatching {
                if (!syncSupport()) return@runCatching
                val token = chain.args.firstOrNull() as? IBinder ?: return@runCatching
                val handler = chain.thisObject ?: return@runCatching
                val remotes = requestedRemotes.get(handler) as? ArrayMap<*, *>
                    ?: return@runCatching
                val remote = remotes[token] as? RemoteTransition
                if (remote?.debugName != "QuickstepLaunch") return@runCatching
                // 名前だけでは純正の遷移と区別できない。専用ブリッジの応答と実際のランナーを照合する。
                val runner = ParallelTransitionBridge.queryRecentsRunner(remote) ?: return@runCatching
                val expectedBinder = runner.asBinder() ?: return@runCatching
                val info = chain.args.getOrNull(1) as? TransitionInfo ?: return@runCatching
                val mixedClosing = hasMixedClosingTasks(info.changes, { it.mode }, { taskKind(it.taskInfo) })
                synchronized(this) {
                    if (suspended || context.health.bypass) return@runCatching
                    // ホームまで非表示になると、取り消し時に前面へ戻しても表示が復旧しない。
                    if (mixedClosing) {
                        sessions.remove(token)
                        if (remote.recentsAnimationRunner?.asBinder() === expectedBinder) {
                            remote.setRecentsAnimationRunner(null)
                        }
                        context.logInfo("PARALLEL_BRIDGE_SKIPPED_MIXED_CLOSING token=$token")
                        return@runCatching
                    }
                    if (remote.recentsAnimationRunner == null) {
                        remote.setRecentsAnimationRunner(runner)
                        context.logInfo("PARALLEL_BRIDGE_RESTORED token=$token")
                    }
                    if (remote.recentsAnimationRunner?.asBinder() === expectedBinder) {
                        sessions[token] = WeakReference(expectedBinder)
                    }
                }
            }.onFailure { context.logWarn("並列起動を準備できないため純正の遷移処理を続行します", it) }
            chain.proceed()
        }
    }

    private fun installFinishRollback(
        context: HookContext,
        parent: HookTransaction,
        isEnabled: () -> Boolean,
    ) = context.installHooks(parent) { tx ->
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
        val transition = controller.getDeclaredField("mTransition").apply { isAccessible = true }
        val runnerField = resolveRecentsRunnerField(controller, IRecentsAnimationRunner::class.java)
        val rollback = RecentsFinishRollback(controller, taskState) { info ->
            taskKind(info as? ActivityManager.RunningTaskInfo)
        }
        context.intercept(tx, finish) { chain ->
            val controllerObj = chain.thisObject ?: return@intercept chain.proceed()
            if (isEnabled()) {
                runCatching {
                    val toHome = chain.args.firstOrNull() as? Boolean ?: return@runCatching
                    val token = transition.get(controllerObj) as? IBinder ?: return@runCatching
                    val runner = runnerField.get(controllerObj) as? IRecentsAnimationRunner ?: return@runCatching
                    val owned = synchronized(this) {
                        val expectedBinder = sessions[token]?.get()
                        val matches = !context.health.bypass && expectedBinder != null &&
                            runner.asBinder() === expectedBinder
                        if (matches) sessions.remove(token)
                        matches
                    }
                    rollback.normalize(controllerObj, toHome, owned) { mode, moved, remaining ->
                        context.logInfo(
                            "PARALLEL_FINISH_ROLLBACK_NORMALIZED mode=$mode moved=$moved remaining=$remaining"
                        )
                    }
                }.onFailure { context.logWarn("並列起動の終了処理を調整できませんでした", it) }
            }
            chain.proceed()
        }
    }
}

/** M08 では mListener を使う。別名の場合も同じ型の候補が一意に定まる場合だけ採用する。 */
internal fun resolveRecentsRunnerField(controller: Class<*>, runnerType: Class<*>): Field {
    val candidates = controller.declaredFields.filter {
        !Modifier.isStatic(it.modifiers) && runnerType.isAssignableFrom(it.type)
    }
    return (candidates.firstOrNull { it.name == "mListener" }
        ?: candidates.firstOrNull { it.name == "mRunner" }
        ?: candidates.single()).apply { isAccessible = true }
}

// M08 の TransitionUtil.isClosingType と同じ対象に限定する。
private const val TRANSIT_CLOSE = 2
private const val TRANSIT_TO_BACK = 4

internal inline fun <T> hasMixedClosingTasks(
    changes: List<T>,
    mode: (T) -> Int,
    kind: (T) -> TaskKind,
): Boolean {
    var hasHome = false
    var hasApp = false
    for (change in changes) {
        when (mode(change)) {
            TRANSIT_CLOSE, TRANSIT_TO_BACK -> when (kind(change)) {
                TaskKind.HOME -> hasHome = true
                TaskKind.APP -> hasApp = true
                TaskKind.RECENTS, TaskKind.UNKNOWN -> Unit
            }
        }
        if (hasHome && hasApp) return true
    }
    return false
}

/** 未初期化の null も含め、最初に書き換えた時点の値を一度だけ戻す。 */
internal class ReversibleFlag(private val read: () -> Boolean?, private val write: (Boolean?) -> Unit) {
    private var saved: Boolean? = null
    private var changed = false

    fun set(value: Boolean) {
        if (!changed) saved = read()
        write(value)
        changed = true
    }

    fun restore() {
        if (!changed) return
        write(saved)
        changed = false
    }
}
