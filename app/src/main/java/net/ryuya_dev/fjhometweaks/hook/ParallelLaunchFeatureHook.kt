package net.ryuya_dev.fjhometweaks.hook

import android.animation.Animator
import android.app.Activity
import android.app.ActivityOptions
import android.appwidget.AppWidgetHostView
import android.content.Context
import android.content.Intent
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.InputEvent
import android.view.MotionEvent
import android.view.RemoteAnimationTarget
import android.view.View
import android.view.ViewGroup
import android.window.RemoteTransition
import android.window.TransitionInfo
import io.github.libxposed.api.XposedInterface.Invoker
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import net.ryuya_dev.fjhometweaks.anim.ConcurrentCloseOpenController
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class ParallelLaunchFeatureHook : FjHomeFeatureHook {
    override val featureId = TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION
    private val launchView = ThreadLocal<View>()
    private val bypassResumedForConcurrentLaunch = ThreadLocal<Boolean>()

    override var lastUsedDexBinding = false
        private set

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String>? {
        val primary = bridge.findMethod {
            matcher {
                addEqString("QuickstepLaunch")
                paramTypes("android.view.View", "com.android.launcher3.model.data.ItemInfo")
            }
        }.firstOrNull { it.isMethod && it.returnTypeName != "void" }
        val launch = primary ?: bridge.findMethod {
            matcher {
                paramTypes("android.view.View", "com.android.launcher3.model.data.ItemInfo")
                addInvoke {
                    declaredClass(ActivityOptions::class.java)
                    name("makeRemoteAnimation")
                }
            }
        }.firstOrNull { it.isMethod && it.returnTypeName != "void" }
        return launch?.let { mapOf("launch_method" to it.descriptor) }
    }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        val loader = context.classLoader
        val dexLaunch =
            dexBindings["launch_method"]?.let {
                runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull()
            }
        lastUsedDexBinding = dexLaunch != null
        val launch =
            dexLaunch
                ?: loader
                    .loadClass("com.android.launcher3.QuickstepTransitionManager")
                    .getDeclaredMethod(
                        "getActivityLaunchOptions",
                        View::class.java,
                        loader.loadClass("com.android.launcher3.model.data.ItemInfo"),
                    )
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
                val resumed =
                    loader.loadClass("com.android.launcher3.BaseActivity")
                        .getDeclaredMethod("hasBeenResumed")
                check(resumed.returnType == Boolean::class.javaPrimitiveType)
                context.xposed.hook(resumed).intercept { chain ->
                    if (ParallelLaunchController.isSwitchingLaunch() || bypassResumedForConcurrentLaunch.get() == true)
                        true
                    else chain.proceed()
                }
            }
            .onFailure { context.logWarn("割り込み起動用の再開状態フックを設定できませんでした", it) }

        runCatching {
                val startActivity = loader.loadClass("com.android.launcher3.Launcher").getDeclaredMethod(
                    "startActivitySafely",
                    View::class.java,
                    Intent::class.java,
                    loader.loadClass("com.android.launcher3.model.data.ItemInfo"),
                )
                context.xposed.hook(startActivity).intercept { chain ->
                    if (!ConcurrentCloseOpenController.shouldBypassResumedCheck() || !parallelAnimationEnabled(context))
                        return@intercept chain.proceed()
                    val previous = bypassResumedForConcurrentLaunch.get()
                    bypassResumedForConcurrentLaunch.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        if (previous == null) bypassResumedForConcurrentLaunch.remove()
                        else bypassResumedForConcurrentLaunch.set(previous)
                    }
                }
            }
            .onFailure { context.logWarn("同時起動時の起動保留を回避するフックを設定できませんでした", it) }

        fun findIconAt(rootView: View, rawX: Float, rawY: Float): Pair<View, Rect>? {
            if (
                !rootView.isShown ||
                    rootView.alpha <= 0f ||
                    rootView is AppWidgetHostView ||
                    taskView.isInstance(rootView)
            )
                return null
            if (bubble.isInstance(rootView)) {
                val visible = Rect()
                if (
                    rootView.getLocalVisibleRect(visible) &&
                        RectF(screenRect(rootView, visible)).contains(rawX, rawY)
                ) {
                    val icon = iconRect(rootView, bubble, boundsMethod, iconMethod)
                    if (!icon.isEmpty) return rootView to icon
                }
            }
            if (rootView is ViewGroup) {
                for (index in rootView.childCount - 1 downTo 0) {
                    findIconAt(rootView.getChildAt(index), rawX, rawY)?.let {
                        return it
                    }
                }
            }
            return null
        }

        val originalInput = context.xposed.getInvoker(input).setType(Invoker.Type.ORIGIN)
        context.xposed.hook(input).intercept { chain ->
            val consumed =
                runCatching {
                    val event = chain.args.firstOrNull() as? MotionEvent ?: return@runCatching false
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

        context.xposed.hook(launch).intercept { chain ->
            val previous = launchView.get()
            launchView.set(chain.args[0] as? View)
            try {
                chain.proceed()
            } finally {
                if (previous == null) launchView.remove() else launchView.set(previous)
            }
        }

        context.xposed.hook(factory).intercept { chain ->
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
                                    context.logInfo(
                                        "PARALLEL_LAUNCH_SWITCH_DISPATCHED view=${view.javaClass.simpleName} rect=$rect"
                                    )
                                } else
                                    transition.remoteTransition?.let { original ->
                                        val runner =
                                            ParallelLaunchController.createRunner(
                                                view,
                                                rect,
                                                ::findIconAt,
                                            )
                                        transition.setRecentsAnimationRunner(runner)
                                        transition.setRemoteTransition(
                                            ParallelTransitionBridge.wrap(original, runner)
                                        )
                                        context.logInfo(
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
        runCatching { installCloseSpringHook(context) }
            .onFailure { context.logWarn("ホームへ閉じるバネのフックを設定できませんでした", it) }
        runCatching { installConcurrentCloseOpenHooks(context, ::findIconAt) }
            .onFailure { context.logWarn("ホームへ閉じる途中の同時起動フックを設定できませんでした", it) }
        context.logInfo("FjHome の並列起動とジェスチャーフックを有効化しました")
        return true
    }

    private fun parallelAnimationEnabled(context: HookContext): Boolean =
        !ParallelLaunchController.retired && TweaksConfig.parallelAnimationEnabled(context::isEnabled)

    private fun installConcurrentCloseOpenHooks(
        context: HookContext,
        findIconAt: (View, Float, Float) -> Pair<View, Rect>?,
    ) {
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
        val finishApp =
            type
                .getDeclaredMethod("finishRecentsAnimationOnTasksAppeared", Runnable::class.java)
                .apply { isAccessible = true }
        val canceled = type.getMethod("onRecentsAnimationCanceled", HashMap::class.java)
        val finished = type.getMethod("onRecentsAnimationFinished", controller.type)

        var forgetInputProxy: ((Any) -> Unit)? = null
        // 途中までしか登録できなかった場合も、純正の終了を保留するセッションを作らない。
        for (method in listOf(canceled, finished)) {
            context.xposed.hook(method).intercept { chain ->
                chain.thisObject?.let { handler ->
                    forgetInputProxy?.invoke(handler)
                    ConcurrentCloseOpenController.onHandlerEnded(handler)
                }
                chain.proceed()
            }
        }
        context.xposed.hook(finishHome).intercept { chain ->
            val handler = chain.thisObject
            if (handler != null && ConcurrentCloseOpenController.isTracking(handler)) {
                context.logInfo("CONCURRENT_CLOSE_OPEN_HOLD_HOME_FINISH")
                null
            } else chain.proceed()
        }

        context.xposed.hook(appeared).intercept { chain ->
            val handler = chain.thisObject ?: return@intercept chain.proceed()
            val handled =
                runCatching {
                        if (!parallelAnimationEnabled(context) || controller.get(handler) == null)
                            return@runCatching false
                        val gestureState = gesture.get(handler)
                        if (
                            (endTarget.invoke(gestureState) as? Enum<*>)?.name != "HOME" ||
                                (running.get(handler) == null &&
                                    !ConcurrentCloseOpenController.isTracking(handler))
                        )
                            return@runCatching false

                        @Suppress("UNCHECKED_CAST")
                        val targets = chain.args.firstOrNull() as? Array<RemoteAnimationTarget>
                            ?: return@runCatching false
                        val invalidate = Runnable {
                            runCatching { setState.invoke(callback.get(handler), invalidated) }
                                .onFailure { context.logWarn("ジェスチャーの終了状態を設定できませんでした", it) }
                        }
                        ConcurrentCloseOpenController.tryHandleTasksAppeared(
                            handler,
                            topTask.invoke(gestureState) as? Int ?: return@runCatching false,
                            targets,
                            chain.args.getOrNull(1) as? TransitionInfo,
                            createNativeAnimator = { view, opening ->
                                createNativeAnimator?.invoke(handler, view, opening)
                            },
                        ) {
                            runCatching { finishApp.invoke(handler, invalidate) }
                                .onFailure { context.logWarn("純正のアプリ切り替え終了処理に失敗しました", it) }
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
                forgetInputProxy = installClosingIconTouchHook(
                    context,
                    type.getDeclaredMethod("onCalculateEndTarget"),
                    field("mInputConsumerProxy"),
                    field("mContainer"),
                    isHome = { (endTarget.invoke(gesture.get(it)) as? Enum<*>)?.name == "HOME" },
                    isClosing = {
                        // 閉じるバネの終了後も、ホームへの完了を保留している間は押下を保護する。
                        controller.get(it) != null &&
                            (running.get(it) != null || ConcurrentCloseOpenController.isTracking(it))
                    },
                    findIconAt = findIconAt,
                )
            }
            .onFailure { context.logWarn("ホームへ閉じる途中のアイコン押下フックを設定できませんでした", it) }

        runCatching {
                val listener = context.classLoader.loadClass("com.android.launcher3.views.ListenerView")
                val interceptTouch =
                    listener.getDeclaredMethod("onControllerInterceptTouchEvent", MotionEvent::class.java)
                context.xposed.hook(interceptTouch).intercept { chain ->
                    val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
                    if (
                        Looper.myLooper() == Looper.getMainLooper() &&
                            event.actionMasked == MotionEvent.ACTION_DOWN &&
                            event.action == MotionEvent.ACTION_DOWN &&
                            parallelAnimationEnabled(context) &&
                            ConcurrentCloseOpenController.shouldBypassResumedCheck()
                    ) {
                        // 閉じるバネを最後まで再生し、押下は下のアイコンへ渡す。
                        context.logInfo("CONCURRENT_LISTENER_VIEW_SUPPRESSED")
                        false
                    } else chain.proceed()
                }
            }
            .onFailure { context.logWarn("閉じアニメーション中の ListenerView フックを設定できませんでした", it) }
    }

    private fun installClosingIconTouchHook(
        context: HookContext,
        calculateEndTarget: Method,
        inputProxy: Field,
        containerField: Field,
        isHome: (Any) -> Boolean,
        isClosing: (Any) -> Boolean,
        findIconAt: (View, Float, Float) -> Pair<View, Rect>?,
    ): (Any) -> Unit {
        val proxyType = inputProxy.type
        val motion = proxyType.getDeclaredMethod("onInputConsumerMotionEvent", MotionEvent::class.java)
        val consumer = proxyType.getDeclaredField("mInputConsumer").apply { isAccessible = true }
        val onTouchDown = proxyType.getDeclaredField("mOnTouchDownCallback").apply { isAccessible = true }
        val proxyToHandler = WeakHashMap<Any, WeakReference<Any>>()
        val main = Handler(Looper.getMainLooper())

        context.xposed.hook(motion).intercept { chain ->
            val proxy = chain.thisObject ?: return@intercept chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
            if (Looper.myLooper() != main.looper || event.actionMasked != MotionEvent.ACTION_DOWN ||
                event.action != MotionEvent.ACTION_DOWN)
                return@intercept chain.proceed()
            val savedCallback = runCatching {
                val handler = proxyToHandler[proxy]?.get() ?: return@runCatching null
                if (!parallelAnimationEnabled(context) || consumer.get(proxy) != null ||
                    !isClosing(handler) || !isHome(handler))
                    return@runCatching null
                val callback = onTouchDown.get(proxy) ?: return@runCatching null
                val container = containerField.get(handler) ?: return@runCatching null
                val root = try {
                    container.javaClass.getMethod("getRootView").invoke(container) as? View
                } catch (_: NoSuchMethodException) {
                    null
                } ?: (container as? Activity)?.window?.decorView
                val rect = root?.let { findIconAt(it, event.rawX, event.rawY)?.second }
                val raw = "(${event.rawX.toInt()},${event.rawY.toInt()})"
                if (rect == null) {
                    context.logInfo("CONCURRENT_TOUCH_DOWN_MISS raw=$raw")
                    return@runCatching null
                }
                context.logInfo("CONCURRENT_TOUCH_DOWN_ICON_HIT rect=$rect raw=$raw")
                onTouchDown.set(proxy, null)
                ConcurrentCloseOpenController.noteClosingIconTouchDown()
                callback
            }.onFailure { context.logWarn("閉じアニメーション中の押下を判定できませんでした", it) }
                .getOrNull() ?: return@intercept chain.proceed()

            // 入力先の初期化に失敗したときは、次の押下で純正の処理を再試行できるようにする。
            var completed = false
            try {
                chain.proceed().also { completed = true }
            } finally {
                runCatching {
                    if (!completed || consumer.get(proxy) == null) onTouchDown.set(proxy, savedCallback)
                }.onFailure { context.logWarn("押下時のコールバックを復元できませんでした", it) }
            }
        }
        context.xposed.hook(calculateEndTarget).intercept { chain ->
            val handler = chain.thisObject
            if (handler != null && Looper.myLooper() == main.looper) {
                runCatching {
                    if (isHome(handler)) inputProxy.get(handler)?.let { proxyToHandler[it] = WeakReference(handler) }
                }.onFailure { context.logWarn("ホームへ閉じる入力先を登録できませんでした", it) }
            }
            chain.proceed()
        }
        return { handler ->
            val forget = Runnable {
                runCatching {
                    val proxy = inputProxy.get(handler) ?: return@Runnable
                    if (proxyToHandler[proxy]?.get() === handler) proxyToHandler.remove(proxy)
                }.onFailure { context.logWarn("ホームへ閉じる入力先を解除できませんでした", it) }
            }
            if (Looper.myLooper() == main.looper) forget.run() else main.postAtFrontOfQueue(forget)
        }
    }

    private fun installCloseSpringHook(context: HookContext) {
        val loader = context.classLoader
        val rectAnim = loader.loadClass("com.android.quickstep.util.RectFSpringAnim")
        val start = rectAnim.getDeclaredMethod(
            "start",
            Context::class.java,
            loader.loadClass("com.android.launcher3.DeviceProfile"),
            PointF::class.java,
        )
        val springs = arrayOf(
            Triple(rectAnim.getDeclaredField("mRectScaleAnim"), 240f, 0.96f),
            Triple(rectAnim.getDeclaredField("mRectXSpring"), 380f, 0.96f),
            Triple(rectAnim.getDeclaredField("mRectYSpring"), 350f, 0.96f),
        )
        for ((field, _) in springs) field.isAccessible = true
        val getter = springs.first().first.type.getMethod("getSpring")
        val forceType = getter.returnType
        val setStiffness = forceType.getMethod("setStiffness", Float::class.javaPrimitiveType)
        val setDamping = forceType.getMethod("setDampingRatio", Float::class.javaPrimitiveType)

        context.xposed.hook(start).intercept { chain ->
            // 純正の開始処理で各バネが生成されてから、初回描画の前に調整する。
            val result = chain.proceed()
            if (parallelAnimationEnabled(context)) {
                runCatching {
                    var applied = false
                    for ((field, stiffness, damping) in springs) {
                        val animation = field.get(chain.thisObject) ?: continue
                        val force = getter.invoke(animation) ?: continue
                        setStiffness.invoke(force, stiffness)
                        setDamping.invoke(force, damping)
                        applied = true
                    }
                    if (applied) context.logInfo("PARALLEL_CLOSE_SPRING_TUNED")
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
    ): Rect {
        val local = Rect(0, 0, view.width, view.height)
        if (bubble.isInstance(view)) {
            val bounds = Rect()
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
        return screenRect(view, local)
    }

    private fun screenRect(view: View, local: Rect): Rect {
        // 親ビューのスクロール・拡縮とウィンドウの画面上の位置を反映する。
        val matrix = android.graphics.Matrix()
        view.transformMatrixToGlobal(matrix)
        val mapped = RectF(local)
        matrix.mapRect(mapped)
        val origin = floatArrayOf(0f, 0f)
        matrix.mapPoints(origin)
        val onScreen = IntArray(2)
        view.getLocationOnScreen(onScreen)
        mapped.offset(onScreen[0] - origin[0], onScreen[1] - origin[1])
        return Rect().also(mapped::round)
    }
}
