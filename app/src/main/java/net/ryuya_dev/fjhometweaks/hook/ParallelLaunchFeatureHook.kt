package net.ryuya_dev.fjhometweaks.hook

import android.app.ActivityOptions
import android.appwidget.AppWidgetHostView
import android.content.Context
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.window.RemoteTransition
import io.github.libxposed.api.XposedInterface.Invoker
import java.lang.reflect.Method
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

class ParallelLaunchFeatureHook : FjHomeFeatureHook {
    override val featureId = TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION
    private val launchView = ThreadLocal<View>()

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String>? =
        bridge
            .findMethod {
                matcher {
                    addEqString("QuickstepLaunch")
                    paramTypes("android.view.View", "com.android.launcher3.model.data.ItemInfo")
                }
            }
            .singleOrNull()
            ?.let { mapOf("launch_method" to it.descriptor) }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        val loader = context.classLoader
        val launch =
            dexBindings["launch_method"]?.let {
                runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull()
            }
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
                    if (ParallelLaunchController.isSwitchingLaunch()) true else chain.proceed()
                }
            }
            .onFailure { context.logWarn("割り込み起動用の再開状態フックを設定できませんでした", it) }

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
            val event = chain.args[0] as? MotionEvent
            val consumed =
                event != null &&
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
        context.logInfo("FjHome の並列起動とジェスチャーフックを有効化しました")
        return true
    }

    private fun parallelAnimationEnabled(context: HookContext): Boolean =
        !ParallelLaunchController.retired &&
            context.isEnabled(
                TweaksConfig.KEY_RESTORE_OPEN_ANIMATION,
                TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION,
            ) &&
            context.isEnabled(
                TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION,
                TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION,
            )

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
            rectAnim.getDeclaredField("mRectScaleAnim") to 240f,
            rectAnim.getDeclaredField("mRectXSpring") to 240f,
            rectAnim.getDeclaredField("mRectYSpring") to 220f,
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
                    for ((field, stiffness) in springs) {
                        val animation = field.get(chain.thisObject) ?: continue
                        val force = getter.invoke(animation) ?: continue
                        setStiffness.invoke(force, stiffness)
                        setDamping.invoke(force, 0.90f)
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
