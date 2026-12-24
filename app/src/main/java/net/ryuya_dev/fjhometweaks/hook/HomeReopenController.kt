package net.ryuya_dev.fjhometweaks.hook

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.view.RemoteAnimationTarget
import android.view.View
import android.window.TransitionInfo
import dev.ryuya.xposedkit.HookTransaction
import io.github.libxposed.api.XposedInterface.Invoker
import java.lang.reflect.Method
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/** 同じタスクの起動をシステムの終了応答まで保留する。描画面は取得しない。 */
internal class HomeReopenController(
    private val context: HookContext,
    startActivity: Method,
    item: Class<*>,
) {
    private val main = Handler(Looper.getMainLooper())
    private val handlerType = context.classLoader.loadClass("com.android.quickstep.AbsSwipeUpHandler")
    private val gesture = handlerType.superclass.getDeclaredField("mGestureState").apply { isAccessible = true }
    private val container = field("mContainer")
    private val controller = field("mRecentsAnimationController")
    private val targets = field("mRecentsAnimationTargets")
    private val findTask = targets.type.getMethod("findTask", Int::class.javaPrimitiveType)
    private val endTarget = gesture.type.getMethod("getEndTarget")
    private val topTask = gesture.type.getMethod("getTopRunningTaskId")
    private val finishList = controller.type.getDeclaredField("mPendingFinishCallbacks").apply { isAccessible = true }
    private val finishToHome = controller.type.getMethod("getFinishTargetIsLauncher")
    private val taskUser = ActivityManager.RunningTaskInfo::class.java.getField("userId")
    private val userId = UserHandle::class.java.getMethod("getIdentifier")
    private val itemUser = item.getField("user")
    private val itemType = item.getField("itemType")
    private val taskItem = context.classLoader.loadClass("com.android.launcher3.model.data.TaskItemInfo")
    private val getTaskId = taskItem.getMethod("getTaskId")
    private val itemIntent = item.getMethod("getIntent")
    private val appInfo = runCatching {
        context.classLoader.loadClass("com.android.launcher3.model.data.WorkspaceItemInfo").getMethod("getAppInfo")
    }.getOrNull()

    private val base = context.classLoader.loadClass("com.android.launcher3.BaseActivity")
    private val resumed = context.xposed.getInvoker(base.getDeclaredMethod("hasBeenResumed")).setType(Invoker.Type.ORIGIN)
    private val launch = context.xposed.getInvoker(startActivity).setType(Invoker.Type.ORIGIN)
    private val callbacks = startActivity.returnType.getConstructor()
    private val add = startActivity.returnType.getMethod("add", Runnable::class.java)
    private val remove = startActivity.returnType.getMethod("remove", Runnable::class.java)
    private val destroy = startActivity.returnType.getMethod("executeAllAndDestroy")
    private var current: Close? = null

    private fun field(name: String) = handlerType.getDeclaredField(name).apply { isAccessible = true }

    private fun enabled() = !ParallelLaunchController.retired &&
        context.isEnabled(TweaksConfig.KEY_RESTORE_OPEN_ANIMATION, TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION)

    fun install(parent: HookTransaction? = null) = context.installHooks(parent) { tx ->
        context.intercept(tx, base.getDeclaredMethod("onResume")) { chain ->
            val result = chain.proceed()
            current?.takeIf { it.launcher === chain.thisObject && it.state.finished }?.scheduleResume()
            result
        }
        context.intercept(tx, handlerType.getDeclaredMethod("invalidateHandler")) { chain ->
            current?.takeIf { it.handler === chain.thisObject }?.state?.onHandlerInvalidated()
            chain.proceed()
        }
        // 終点決定より後に描画対象が届く場合も、両方が揃った時点で登録する。
        val started = handlerType.getDeclaredMethod(
            "onRecentsAnimationStart", controller.type, targets.type, TransitionInfo::class.java,
        )
        for (method in listOf(started, handlerType.getDeclaredMethod("onCalculateEndTarget"))) {
            context.intercept(tx, method) { chain ->
                val result = chain.proceed()
                if (Looper.myLooper() == main.looper && enabled()) {
                    runCatching { chain.thisObject?.let(::observe) }
                        .onFailure { context.logWarn("ホーム復帰の照合を中止しました (${it.javaClass.simpleName})") }
                }
                result
            }
        }
    }

    private fun observe(handler: Any) {
        if (current?.handler === handler) return
        clear("new-gesture")
        val state = gesture.get(handler)
        if ((endTarget.invoke(state) as? Enum<*>)?.name != "HOME") return
        val owner = container.get(handler) as? Activity ?: return
        val recents = controller.get(handler) ?: return
        val apps = targets.get(handler) ?: return
        val id = topTask.invoke(state) as Int
        val target = findTask.invoke(apps, id) as? RemoteAnimationTarget ?: return
        if (target.mode != RemoteAnimationTarget.MODE_CLOSING) return
        val info = target.taskInfo ?: return
        // 起動時の実コンポーネントを使う。別画面へ遷移した後の最前面だけでは判定しない。
        val icon = icon(info.baseIntent, taskUser.getInt(info))
        val task = ClosingTask.resolve(
            id, target.taskId, info.taskId, icon, info.origActivity?.flattenToString(),
        ) ?: return
        val close = Close(handler, owner, task, recents)
        current = close
        runCatching { close.observeFinish() }.onFailure { close.state.cancel("observe-failed") }
    }

    private fun icon(intent: Intent?, user: Int): LauncherIcon? {
        if (intent == null || intent.action != Intent.ACTION_MAIN || !intent.hasCategory(Intent.CATEGORY_LAUNCHER) ||
            intent.data != null || intent.type != null || intent.identifier != null || intent.selector != null ||
            intent.flags and (Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT) != 0) return null
        return LauncherIcon(intent.component?.flattenToString() ?: return null, user)
    }

    // 純正クリック処理がホーム項目にひも付くアプリ情報を渡す場合も、同じ参照だけを許可する。
    private fun launchItem(view: View): Any? {
        val tag = view.tag
        return if (appInfo != null && appInfo.declaringClass.isInstance(tag)) appInfo.invoke(tag) ?: tag else tag
    }

    private fun matches(task: ClosingTask, item: Any?, intent: Intent? = null): Boolean {
        if (item == null || !itemType.declaringClass.isInstance(item)) return false
        val user = itemUser.get(item) as? UserHandle ?: return false
        val id = userId.invoke(user) as Int
        val source = icon(itemIntent.invoke(item) as? Intent, id)
        val taskId = if (taskItem.isInstance(item)) getTaskId.invoke(item) as Int else null
        return task.matches(source, itemType.getInt(item), taskId) &&
            (intent == null || icon(intent, id) == source)
    }

    fun isTracking(handler: Any) = current?.handler === handler && enabled()

    fun sameTouch(handler: Any, view: View): Boolean {
        val close = current?.takeIf { it.handler === handler && enabled() } ?: return false
        return runCatching { matches(close.task, launchItem(view)) }.getOrDefault(false)
    }

    fun defer(owner: Any?, view: View?, intent: Intent?, item: Any?): Any? {
        if (Looper.myLooper() != main.looper) return null
        val close = current ?: return null
        return runCatching {
            if (!enabled() || close.launcher !== owner || view == null || !view.isAttachedToWindow ||
                intent == null || item == null || launchItem(view) !== item || !matches(close.task, item, intent)) {
                close.state.cancel("other-launch")
                return null
            }
            close.hold(Request(view, Intent(intent), item))
        }.getOrElse {
            close.state.cancel("hold-failed")
            null
        }
    }

    fun onHandlerEnded(handler: Any, canceled: Boolean) {
        onMain {
            val close = current?.takeIf { it.handler === handler } ?: return@onMain
            if (canceled) close.state.cancel("canceled")
            else if (close.state.pending != null) close.log("finish-requested")
        }
    }

    fun onTasksAppeared(handler: Any, targets: Array<RemoteAnimationTarget>) {
        val close = current?.takeIf { it.handler === handler } ?: return
        for (target in targets) {
            close.log("appeared", target.taskId, target.mode)
            if (target.mode == RemoteAnimationTarget.MODE_OPENING) close.state.onOpeningTask(target.taskId)
        }
    }

    fun clear(reason: String) = onMain { current?.state?.cancel(reason) }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) action() else main.postAtFrontOfQueue { action() }
    }

    private class Request(val view: View, val intent: Intent, val item: Any)

    private inner class Close(
        val handler: Any,
        val launcher: Activity,
        val task: ClosingTask,
        val recents: Any,
    ) : View.OnAttachStateChangeListener {
        val state = HomeReopenState<Request>(task, ::release)
        private var result: Any? = null
        private val watchdog = Runnable { state.cancel("timeout") }
        private val resume = Runnable {
            if (current !== this) return@Runnable
            runCatching {
                if (!enabled() || launcher.isDestroyed || launcher.isFinishing) state.cancel("unavailable")
                else state.tryResume(resumed.invoke(launcher) == true)
            }.onFailure { state.cancel("resume-failed") }
        }
        private val completed = Runnable {
            if (current !== this) return@Runnable
            val home = runCatching { finishToHome.invoke(recents) == true }.getOrDefault(false)
            state.onRecentsComplete(home)
            if (state.finished) scheduleResume()
        }

        fun observeFinish() {
            // onRecentsAnimationFinished は終了要求の通知。システムの応答を受ける純正リストを使う。
            main.postDelayed(watchdog, 4000L)
            add.invoke(finishList.get(recents), completed)
        }

        fun scheduleResume() {
            // 同じリストに登録された純正の終了処理とハンドラー破棄を先に終える。
            main.removeCallbacks(resume)
            main.post(resume)
        }

        fun hold(request: Request): Any {
            val list = result ?: callbacks.newInstance().also { result = it }
            val previous = state.hold(request)
            previous?.view?.removeOnAttachStateChangeListener(this)
            request.view.addOnAttachStateChangeListener(this)
            if (previous == null) {
                main.removeCallbacks(watchdog)
                main.postDelayed(watchdog, 1200L)
            }
            log(if (previous == null) "hold" else "replace")
            return list
        }

        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            if (state.pending?.view === view) state.cancel("detached")
        }

        private fun release(request: Request?, replay: Boolean, reason: String) {
            if (current === this) current = null
            main.removeCallbacks(watchdog)
            main.removeCallbacks(resume)
            runCatching { remove.invoke(finishList.get(recents), completed) }
            request?.view?.removeOnAttachStateChangeListener(this)
            val list = result ?: return
            val done = Runnable { runCatching { destroy.invoke(list) } }
            // 元の呼び出しチェーンは保持せず、起動元の終了通知だけを純正の戻り値へつなぐ。
            runCatching {
                if (replay && request != null && enabled() && request.view.isAttachedToWindow &&
                    launchItem(request.view) === request.item && matches(task, request.item, request.intent)) {
                    log("resume-$reason")
                    // 呼び出し元の QuickstepLauncher へ再入せず、保留した基底実装だけを実行する。
                    val actual = launch.invokeSpecial(launcher, request.view, request.intent, request.item)
                    if (actual != null) {
                        add.invoke(actual, done)
                        return
                    }
                } else log("drop-$reason")
            }.onFailure { context.logWarn("保留起動を終了しました (${it.javaClass.simpleName})") }
            done.run()
        }

        fun log(reason: String, targetId: Int = task.id, mode: Int = RemoteAnimationTarget.MODE_CLOSING) {
            val phase = if (state.finished) "finished" else "closing"
            context.logInfo("HOME_REOPEN closingId=${task.id} targetId=$targetId mode=$mode handler=$phase reason=$reason")
        }
    }
}
