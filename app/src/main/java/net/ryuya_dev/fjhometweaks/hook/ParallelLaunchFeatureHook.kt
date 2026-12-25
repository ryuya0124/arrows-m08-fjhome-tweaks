package net.ryuya_dev.fjhometweaks.hook

import android.animation.Animator
import android.app.ActivityOptions
import android.appwidget.AppWidgetHostView
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Looper
import android.view.InputEvent
import android.view.MotionEvent
import android.view.RemoteAnimationTarget
import android.view.View
import android.view.ViewGroup
import android.window.RemoteTransition
import android.window.TransitionInfo
import dev.ryuya.xposedkit.HookTransaction
import io.github.libxposed.api.XposedInterface.Invoker
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.anim.ConcurrentCloseOpenController
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class ParallelLaunchFeatureHook : FjHomeFeatureHook {
    override val featureId = TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION
    @Volatile private var reopen: HomeReopenController? = null

    @Volatile private var closingTouch: ClosingIconTouchHook? = null

    internal fun clearReopen(reason: String) {
        closingTouch?.clear()
        reopen?.clear(reason)
    }

    private val launchView = ThreadLocal<View>()
    private val bypassResumedForConcurrentLaunch = ThreadLocal<Boolean>()

    override var lastUsedDexBinding = false
        private set

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String>? {
        val launch = bridge.findMethod {
            matcher {
                declaredClass("com.android.launcher3.QuickstepTransitionManager")
                paramTypes("android.view.View", "com.android.launcher3.model.data.ItemInfo")
                returnType("com.android.launcher3.util.ActivityOptionsWrapper")
                addInvoke {
                    declaredClass(ActivityOptions::class.java)
                    name("makeRemoteAnimation")
                    paramTypes("android.view.RemoteAnimationAdapter", "android.window.RemoteTransition")
                }
            }
        }.singleOrNull { it.isMethod }
        return launch?.let { mapOf("launch_method" to it.descriptor) }
    }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        context.installHooks { tx ->
            if (!registerHooks(context, dexBindings, tx)) return false
        }
        return true
    }

    private fun registerHooks(context: HookContext, dexBindings: Map<String, String>, tx: HookTransaction): Boolean {
        val loader = context.classLoader
        val manager = loader.loadClass("com.android.launcher3.QuickstepTransitionManager")
        val item = loader.loadClass("com.android.launcher3.model.data.ItemInfo")
        fun valid(method: Method) = method.declaringClass == manager &&
            !Modifier.isStatic(method.modifiers) &&
            method.parameterTypes.contentEquals(arrayOf(View::class.java, item)) &&
            method.returnType.declaredFields.any {
                !Modifier.isStatic(it.modifiers) && it.type == ActivityOptions::class.java
            }
        val dexLaunch =
            dexBindings["launch_method"]?.let {
                runCatching { DexMethod(it).getMethodInstance(loader).takeIf(::valid) }.getOrNull()
            }
        lastUsedDexBinding = dexLaunch != null
        val launch = dexLaunch ?: manager.getDeclaredMethod("getActivityLaunchOptions", View::class.java, item)
            .takeIf(::valid) ?: return false
        val factory =
            ActivityOptions::class
                .java
                .getDeclaredMethod(
                    "makeRemoteAnimation",
                    loader.loadClass("android.view.RemoteAnimationAdapter"),
                    RemoteTransition::class.java,
                )
        val service = loader.loadClass("com.android.quickstep.TouchInteractionService")
        val input =
            service.getDeclaredMethod("onInputEvent", InputEvent::class.java).apply {
                isAccessible = true
            }
        val monitorType = loader.loadClass("com.android.systemui.shared.system.InputMonitorCompat")
        val pilfer = monitorType.getMethod("pilferPointers")
        val getter =
            runCatching {
                    service
                        .getDeclaredMethod("getInputMonitorCompat", Int::class.javaPrimitiveType)
                        .apply { isAccessible = true }
                }
                .getOrNull()
        val field =
            if (getter == null)
                service.getDeclaredField("mInputMonitorCompat").apply { isAccessible = true }
            else null
        val taskView = loader.loadClass("com.android.quickstep.views.TaskView")
        val bubble = loader.loadClass("com.android.launcher3.BubbleTextView")
        val boundsMethod =
            runCatching { bubble.getMethod("getIconBounds", Rect::class.java) }.getOrNull()
        val iconMethod = runCatching { bubble.getMethod("getIcon") }.getOrNull()

        runCatching {
            context.installHooks(tx) { optional ->
                val resumed =
                    loader.loadClass("com.android.launcher3.BaseActivity")
                        .getDeclaredMethod("hasBeenResumed")
                check(resumed.returnType == Boolean::class.javaPrimitiveType)
                context.intercept(optional, resumed) { chain ->
                    if (ParallelLaunchController.isSwitchingLaunch() || bypassResumedForConcurrentLaunch.get() == true)
                        true
                    else chain.proceed()
                }
            }
        }.onFailure { context.logWarn("割り込み起動用の再開状態フックを設定できませんでした", it) }

        runCatching {
            context.installHooks(tx) { optional ->
                val startActivity = loader.loadClass("com.android.launcher3.Launcher").getDeclaredMethod(
                    "startActivitySafely",
                    View::class.java,
                    Intent::class.java,
                    loader.loadClass("com.android.launcher3.model.data.ItemInfo"),
                )
                context.intercept(optional, startActivity) { chain ->
                    reopen?.defer(
                        chain.thisObject, chain.args[0] as? View, chain.args[1] as? Intent, chain.args[2],
                    )?.let { return@intercept it }
                    // 別アイコンの再開判定を迂回するのは、そのクリックから入った起動処理中だけ。
                    val concurrent = ConcurrentCloseOpenController.hasActiveSession() ||
                        (closingTouch?.isParallelClick(chain.args[0]) == true &&
                            ConcurrentCloseOpenController.shouldBypassResumedCheck())
                    if (!concurrent || !parallelAnimationEnabled(context)) return@intercept chain.proceed()
                    val previous = bypassResumedForConcurrentLaunch.get()
                    bypassResumedForConcurrentLaunch.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        if (previous == null) bypassResumedForConcurrentLaunch.remove()
                        else bypassResumedForConcurrentLaunch.set(previous)
                    }
                }
                runCatching {
                    optional.addCleanup { reopen = null }
                    reopen = HomeReopenController(context, startActivity, item).also { it.install(optional) }
                }.onFailure { context.logWarn("同一タスクの再起動保留を設定できませんでした", it) }
            }
        }.onFailure { context.logWarn("同時起動時の起動保留を回避するフックを設定できませんでした", it) }

        fun findIconAt(rootView: View, rawX: Float, rawY: Float): Pair<View, Rect>? {
            val scratch = IconBounds()
            fun search(view: View): Pair<View, Rect>? {
                if (!view.isShown || view.alpha <= 0f || view is AppWidgetHostView || taskView.isInstance(view))
                    return null
                if (bubble.isInstance(view) && view.getLocalVisibleRect(scratch.local)) {
                    val hit = scratch.screenRect(view)
                    if (rawX >= hit.left && rawX < hit.right && rawY >= hit.top && rawY < hit.bottom) {
                        val icon = iconRect(view, bubble, boundsMethod, iconMethod, scratch)
                        if (!icon.isEmpty) return view to icon
                    }
                }
                if (view is ViewGroup) {
                    for (index in view.childCount - 1 downTo 0) {
                        search(view.getChildAt(index))?.let { return it }
                    }
                }
                return null
            }
            return search(rootView)
        }

        val originalInput = context.xposed.getInvoker(input).setType(Invoker.Type.ORIGIN)
        context.intercept(tx, input) { chain ->
            val consumed =
                runCatching {
                    val event = chain.args.firstOrNull() as? MotionEvent ?: return@runCatching false
                    closingTouch?.monitor(event)
                    ParallelLaunchController.onInputEvent(event) { displayId, cancelOriginal ->
                        val monitor =
                            if (getter != null) getter.invoke(chain.thisObject, displayId)
                            else field?.get(chain.thisObject)
                        if (monitor == null) false
                        else {
                            pilfer.invoke(monitor)
                            // 純正側が既に受け取った押下を打ち切り、次の入力列へ状態を残さない。
                            if (cancelOriginal) {
                                val cancel = MotionEvent.obtain(event)
                                try {
                                    cancel.action = MotionEvent.ACTION_CANCEL
                                    runCatching { originalInput.invoke(chain.thisObject, cancel) }
                                        .onFailure { context.logWarn("純正ジェスチャーの取り消しに失敗しました", it) }
                                } finally {
                                    cancel.recycle()
                                }
                            }
                            true
                        }
                    }
                }.onFailure { context.logWarn("入力処理に失敗したため純正処理へ戻します", it) }
                    .getOrDefault(false)
            if (consumed) null else chain.proceed()
        }

        context.intercept(tx, launch) { chain ->
            val previous = launchView.get()
            launchView.set(chain.args[0] as? View)
            try {
                chain.proceed()
            } finally {
                if (previous == null) launchView.remove() else launchView.set(previous)
            }
        }

        context.intercept(tx, factory) { chain ->
            val view = launchView.get()
            val transition = chain.args[1] as? RemoteTransition
            if (
                view != null &&
                    transition != null &&
                    parallelAnimationEnabled(context)
            ) {
                runCatching {
                        if (
                            transition.debugName == "QuickstepLaunch" &&
                                generateSequence(view) { it.parent as? View }
                                    .none { it is AppWidgetHostView || taskView.isInstance(it) }
                        ) {
                            val rect = iconRect(view, bubble, boundsMethod, iconMethod)
                            if (!rect.isEmpty) {
                                ConcurrentCloseOpenController.recordPendingLaunch(view, rect)
                                if (ParallelLaunchController.hasActiveSession()) {
                                    ParallelLaunchController.recordPendingLaunch(view, rect)
                                    if (BuildConfig.DEBUG) context.logInfo(
                                        "PARALLEL_LAUNCH_SWITCH_DISPATCHED view=${view.javaClass.simpleName} rect=$rect"
                                    )
                                } else if (ParallelLaunchController.canAttach())
                                    transition.remoteTransition?.let { original ->
                                        val runner =
                                            ParallelLaunchController.createRunner(
                                                view,
                                                rect,
                                                context.health,
                                                ::findIconAt,
                                                paramsProvider = { context.animationParams },
                                            )
                                        transition.setRecentsAnimationRunner(runner)
                                        transition.setRemoteTransition(
                                            ParallelTransitionBridge.wrap(original, runner)
                                        )
                                        if (BuildConfig.DEBUG) context.logInfo(
                                            "PARALLEL_LAUNCH_ATTACHED view=${view.javaClass.simpleName} rect=$rect"
                                        )
                                    }
                            }
                        }
                    }
                    .onFailure { context.logWarn("並列起動を設定できないため純正アニメーションを使用します", it) }
            }
            chain.proceed()
        }
        runCatching { context.installHooks(tx) { installCloseSpringHook(context, it) } }
            .onFailure { context.logWarn("ホームへ閉じるバネのフックを設定できませんでした", it) }
        runCatching { context.installHooks(tx) { installConcurrentCloseOpenHooks(context, it) } }
            .onFailure { context.logWarn("ホームへ閉じる途中の同時起動フックを設定できませんでした", it) }
        context.logInfo("FjHome の並列起動とジェスチャーフックを有効化しました")
        return true
    }

    private fun parallelAnimationEnabled(context: HookContext): Boolean =
        !ParallelLaunchController.retired && TweaksConfig.parallelAnimationEnabled(context::isEnabled)

    private fun installConcurrentCloseOpenHooks(context: HookContext, tx: HookTransaction) {
        val type = context.classLoader.loadClass("com.android.quickstep.AbsSwipeUpHandler")
        fun field(name: String): Field {
            var owner: Class<*>? = type
            while (owner != null) {
                try {
                    return owner.getDeclaredField(name).apply { isAccessible = true }
                } catch (_: NoSuchFieldException) {
                    owner = owner.superclass
                }
            }
            throw NoSuchFieldException(name)
        }

        val controller = field("mRecentsAnimationController")
        val gesture = field("mGestureState")
        val running = field("mRunningWindowAnim")
        val callback = field("mStateCallback")
        val endTarget = gesture.type.getMethod("getEndTarget")
        val topTask = gesture.type.getMethod("getTopRunningTaskId")
        val setState = callback.type.getMethod("setStateOnUiThread", Int::class.javaPrimitiveType)
        val invalidated =
            field("STATE_GESTURE_CANCELLED").getInt(null) or
                field("STATE_HANDLER_INVALIDATED").getInt(null)

        val createNativeAnimator = runCatching {
            val container = field("mContainer")
            val launcher = context.classLoader.loadClass("com.android.launcher3.uioverrides.QuickstepLauncher")
            val manager = context.classLoader.loadClass("com.android.launcher3.QuickstepTransitionManager")
            val getManager = launcher.getMethod("getAppTransitionManager")
            val targetArray = Array<RemoteAnimationTarget>::class.java
            val getOpening = manager.getDeclaredMethod(
                "getOpeningWindowAnimators",
                View::class.java,
                targetArray,
                targetArray,
                targetArray,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            fun create(handler: Any, view: View, opening: RemoteAnimationTarget): Animator? {
                if (!view.isAttachedToWindow) return null
                val containerObj = container.get(handler)
                if (!launcher.isInstance(containerObj)) return null
                val transitionManager = getManager.invoke(containerObj) ?: return null
                return getOpening.invoke(
                    transitionManager,
                    view,
                    arrayOf(opening),
                    emptyArray<RemoteAnimationTarget>(),
                    emptyArray<RemoteAnimationTarget>(),
                    false,
                ) as? Animator
            }
            ::create
        }.onFailure { context.logWarn("純正の起動アニメーターを解決できませんでした", it) }.getOrNull()

        val appeared =
            type.getMethod(
                "onTasksAppeared",
                Array<RemoteAnimationTarget>::class.java,
                TransitionInfo::class.java,
            )
        val finishHome =
            type.getDeclaredMethod("finishCurrentTransitionToHome").apply { isAccessible = true }
        val originalFinishHome = context.xposed.getInvoker(finishHome).setType(Invoker.Type.ORIGIN)
        val finishApp =
            type
                .getDeclaredMethod("finishRecentsAnimationOnTasksAppeared", Runnable::class.java)
                .apply { isAccessible = true }
        val canceled = type.getMethod("onRecentsAnimationCanceled", HashMap::class.java)
        val finished = type.getMethod("onRecentsAnimationFinished", controller.type)

        fun home(handler: Any) = (endTarget.invoke(gesture.get(handler)) as? Enum<*>)?.name == "HOME"
        val calculate = type.getDeclaredMethod("onCalculateEndTarget")
        context.intercept(tx, calculate) { chain ->
            val owner = chain.thisObject?.takeIf { runCatching { home(it) }.getOrDefault(false) }
            ConcurrentCloseOpenController.beginGesture(owner)
            chain.proceed()
        }
        context.intercept(tx, type.getDeclaredMethod("invalidateHandler")) { chain ->
            chain.thisObject?.let(ConcurrentCloseOpenController::invalidateGesture)
            chain.proceed()
        }

        // 途中までしか登録できなかった場合も、純正の終了を保留するセッションを作らない。
        for (method in listOf(canceled, finished)) {
            context.intercept(tx, method) { chain ->
                chain.thisObject?.let { handler ->
                    reopen?.onHandlerEnded(handler, method == canceled)
                    closingTouch?.ended(handler, method == canceled)
                    ConcurrentCloseOpenController.onHandlerEnded(handler)
                }
                chain.proceed()
            }
        }
        context.intercept(tx, finishHome) { chain ->
            val handler = chain.thisObject
            if (handler != null && ConcurrentCloseOpenController.isTracking(handler)) {
                if (BuildConfig.DEBUG) context.logInfo("CONCURRENT_CLOSE_OPEN_HOLD_HOME_FINISH")
                null
            } else chain.proceed()
        }

        context.intercept(tx, appeared) { chain ->
            val handler = chain.thisObject ?: return@intercept chain.proceed()
            @Suppress("UNCHECKED_CAST")
            val targets = chain.args.firstOrNull() as? Array<RemoteAnimationTarget>
            val handled =
                runCatching {
                        if (targets == null) return@runCatching false
                        if (Looper.myLooper() == Looper.getMainLooper())
                            reopen?.onTasksAppeared(handler, targets)
                        if (!parallelAnimationEnabled(context) || controller.get(handler) == null)
                            return@runCatching false
                        val gestureState = gesture.get(handler)
                        if (
                            (endTarget.invoke(gestureState) as? Enum<*>)?.name != "HOME" ||
                                (running.get(handler) == null &&
                                    !ConcurrentCloseOpenController.isTracking(handler))
                        )
                            return@runCatching false

                        val closingId = topTask.invoke(gestureState) as? Int ?: return@runCatching false
                        if (BuildConfig.DEBUG) {
                            val phase = if (ConcurrentCloseOpenController.isTracking(handler)) "tracking" else "closing"
                            for (target in targets) {
                                context.logInfo(
                                    "CONCURRENT_TARGET closingId=$closingId targetId=${target.taskId} mode=${target.mode} handler=$phase"
                                )
                            }
                        }
                        val finish = TransitionFinish(
                            original = { originalFinishHome.invoke(handler) },
                            report = { context.logWarn("遷移の終了処理に失敗しました", it) },
                        )
                        val invalidate = Runnable {
                            finish.run { setState.invoke(callback.get(handler), invalidated) }
                        }
                        ConcurrentCloseOpenController.tryHandleTasksAppeared(
                            handler,
                            closingId,
                            targets,
                            chain.args.getOrNull(1) as? TransitionInfo,
                            createNativeAnimator = { view, opening ->
                                createNativeAnimator?.invoke(handler, view, opening)
                            },
                        ) {
                            finish.run { finishApp.invoke(handler, invalidate) }
                        }
                    }
                    .onFailure { context.logWarn("同時起動を判定できないため純正処理へ戻します", it) }
                    .getOrDefault(false)
            if (handled) null
            else {
                ConcurrentCloseOpenController.onHandlerEnded(handler)
                chain.proceed()
            }
        }

        runCatching {
            tx.addCleanup { closingTouch = null }
            closingTouch = ClosingIconTouchHook(
                context, field("mInputConsumerProxy"), field("mContainer"),
                closing = {
                    home(it) && controller.get(it) != null &&
                        (running.get(it) != null || ConcurrentCloseOpenController.isTracking(it)) &&
                        (parallelAnimationEnabled(context) || reopen?.isTracking(it) == true)
                },
                parallel = { parallelAnimationEnabled(context) },
                sameTask = { handler, view -> reopen?.sameTouch(handler, view) == true },
            ).also { it.install(calculate, ::home, tx) }
        }.onFailure { context.logWarn("ホームへ閉じる途中のアイコン押下フックを設定できませんでした", it) }
    }

    private fun installCloseSpringHook(context: HookContext, tx: HookTransaction) {
        val loader = context.classLoader
        val rectAnim = loader.loadClass("com.android.quickstep.util.RectFSpringAnim")
        val start = rectAnim.getDeclaredMethod(
            "start",
            Context::class.java,
            loader.loadClass("com.android.launcher3.DeviceProfile"),
            PointF::class.java,
        )
        val scale = rectAnim.getDeclaredField("mRectScaleAnim")
        val springs = arrayOf(
            scale,
            rectAnim.getDeclaredField("mRectXSpring"),
            rectAnim.getDeclaredField("mRectYSpring"),
        )
        for (field in springs) field.isAccessible = true
        val getter = scale.type.getMethod("getSpring")
        val forceType = getter.returnType
        val setStiffness = forceType.getMethod("setStiffness", Float::class.javaPrimitiveType)
        val setDamping = forceType.getMethod("setDampingRatio", Float::class.javaPrimitiveType)

        context.intercept(tx, start) { chain ->
            // 純正の開始処理で各バネが生成されてから、初回描画の前に調整する。
            val result = chain.proceed()
            if (parallelAnimationEnabled(context)) {
                runCatching {
                    var applied = false
                    val params = context.animationParams
                    for (field in springs) {
                        val animation = field.get(chain.thisObject) ?: continue
                        val force = getter.invoke(animation) ?: continue
                        val stiffness = if (field === scale) params.closeScaleStiffness else params.closePosStiffness
                        val damping = if (field === scale) params.closeScaleDamping else params.closePosDamping
                        setStiffness.invoke(force, stiffness)
                        setDamping.invoke(force, damping)
                        applied = true
                    }
                    if (BuildConfig.DEBUG && applied) context.logInfo("PARALLEL_CLOSE_SPRING_TUNED")
                }.onFailure { context.logWarn("ホームへ閉じるバネの調整に失敗しました", it) }
            }
            result
        }
    }

    private fun iconRect(
        view: View,
        bubble: Class<*>,
        boundsMethod: Method?,
        iconMethod: Method?,
        scratch: IconBounds = IconBounds(),
    ): Rect {
        val local = scratch.local
        local.set(0, 0, view.width, view.height)
        if (bubble.isInstance(view)) {
            val bounds = scratch.bounds
            bounds.setEmpty()
            boundsMethod?.invoke(view, bounds)
            if (bounds.isEmpty) {
                val icon = (iconMethod?.invoke(view) as? Drawable)?.bounds
                if (icon != null && !icon.isEmpty) {
                    val left = (view.width - icon.width()) / 2
                    bounds.set(
                        left,
                        view.paddingTop,
                        left + icon.width(),
                        view.paddingTop + icon.height(),
                    )
                }
            }
            if (!bounds.isEmpty) local.set(bounds)
        }
        return scratch.screenRect(view)
    }

    /** 探索ごとに一組だけ用意する。命中時に結果を返した後は再利用しない。 */
    private class IconBounds {
        val local = Rect()
        val bounds = Rect()
        private val matrix = Matrix()
        private val mapped = RectF()
        private val origin = FloatArray(2)
        private val onScreen = IntArray(2)

        fun screenRect(view: View): Rect {
            matrix.reset()
            view.transformMatrixToGlobal(matrix)
            mapped.set(local)
            matrix.mapRect(mapped)
            origin.fill(0f)
            matrix.mapPoints(origin)
            view.getLocationOnScreen(onScreen)
            mapped.offset(onScreen[0] - origin[0], onScreen[1] - origin[1])
            mapped.round(bounds)
            return bounds
        }
    }
}
