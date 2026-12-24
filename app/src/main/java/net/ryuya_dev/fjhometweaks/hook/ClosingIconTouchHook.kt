package net.ryuya_dev.fjhometweaks.hook

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import dev.ryuya.xposedkit.HookTransaction
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import net.ryuya_dev.fjhometweaks.anim.ConcurrentCloseOpenController
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController

/** ホーム復帰中に限って、入力プロキシと通常のウィンドウ配送を同じ押下として扱う。 */
internal class ClosingIconTouchHook(
    private val context: HookContext,
    private val inputProxy: Field,
    private val container: Field,
    private val closing: (Any) -> Boolean,
    private val parallel: () -> Boolean,
    private val sameTask: (Any, View) -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private val finder = ClosingIconFinder(context.classLoader)
    private var handler = WeakReference<Any>(null)
    private var pending: Press? = null
    private var clicking: Press? = null
    private val expire = Runnable { pending = null }
    private val getDisplayId = MotionEvent::class.java.getMethod("getDisplayId")

    private class Press(
        val owner: Activity,
        val layer: ViewGroup,
        val view: View,
        val same: Boolean,
        val tap: ClosingIconTap,
    ) {
        val item = view.tag
        var scheduled = false
    }

    fun clear() {
        if (Looper.myLooper() != main.looper) {
            main.postAtFrontOfQueue { clear() }
            return
        }
        handler.clear()
        main.removeCallbacks(expire)
        pending = null
    }

    fun ended(owner: Any, canceled: Boolean) {
        if (Looper.myLooper() != main.looper) {
            main.postAtFrontOfQueue { ended(owner, canceled) }
            return
        }
        if (handler.get() !== owner) return
        // 正常終了が指を離すより先でも、既に受理した押下は最後まで追跡する。
        if (canceled) clear() else handler.clear()
    }

    fun isParallelClick(view: Any?): Boolean {
        if (Looper.myLooper() != main.looper) return false
        val press = clicking ?: return false
        return press.view === view && !press.same && handler.get() != null
    }

    private inline fun deliverCancel(event: MotionEvent, deliver: () -> Any?): Any? {
        event.action = MotionEvent.ACTION_CANCEL
        return try {
            deliver()
        } finally {
            event.action = MotionEvent.ACTION_UP
        }
    }

    fun install(calculate: Method, home: (Any) -> Boolean, parent: HookTransaction? = null) =
        context.installHooks(parent) { tx -> registerHooks(tx, calculate, home) }

    private fun registerHooks(tx: HookTransaction, calculate: Method, home: (Any) -> Boolean) {
        val loader = context.classLoader
        val workspace = loader.loadClass("com.android.launcher3.Workspace")
        context.intercept(tx, workspace.getDeclaredMethod("isFinishedSwitchingState")) { chain ->
            if (Looper.myLooper() == main.looper && clicking != null) true else chain.proceed()
        }

        val listener = loader.loadClass("com.android.launcher3.views.ListenerView")
        context.intercept(tx, listener.getDeclaredMethod("onControllerInterceptTouchEvent", MotionEvent::class.java)) { chain ->
            val event = chain.args[0] as MotionEvent
            if (event.action == MotionEvent.ACTION_DOWN && matching(event) != null) {
                context.logInfo("CONCURRENT_LISTENER_VIEW_SUPPRESSED")
                false
            } else chain.proceed()
        }

        val layer = loader.loadClass("com.android.launcher3.views.BaseDragLayer")
        val motion = MotionEvent::class.java
        for (method in listOf(
            layer.getDeclaredMethod("dispatchTouchEvent", motion),
            layer.getDeclaredMethod("proxyTouchEvent", motion, Boolean::class.javaPrimitiveType),
        )) {
            context.intercept(tx, method) { chain ->
                val event = chain.args[0] as MotionEvent
                val press = observe(event, layer = chain.thisObject)
                if (event.action != MotionEvent.ACTION_UP || press?.tap?.ready() != true)
                    return@intercept chain.proceed()
                // 純正の押下表示と長押し予約を取り消し、遅延された通常クリックとの二重起動を防ぐ。
                deliverCancel(event) { chain.proceed() }
            }
        }

        // スクロールには本来の指離れを渡す。子のアイコンにまで届く場合だけクリックを取り消す。
        val bubble = loader.loadClass("com.android.launcher3.BubbleTextView")
        context.intercept(tx, bubble.getDeclaredMethod("onTouchEvent", motion)) { chain ->
            val event = chain.args[0] as MotionEvent
            if (event.action != MotionEvent.ACTION_UP || matching(event)?.tap?.rejected != true)
                return@intercept chain.proceed()
            deliverCancel(event) { chain.proceed() }
        }

        val type = inputProxy.type
        val consumer = type.getDeclaredField("mInputConsumer").apply { isAccessible = true }
        val callback = type.getDeclaredField("mOnTouchDownCallback").apply { isAccessible = true }
        context.intercept(tx, type.getDeclaredMethod("onInputConsumerMotionEvent", motion)) { chain ->
            val proxy = chain.thisObject ?: return@intercept chain.proceed()
            val event = chain.args[0] as MotionEvent
            val press = observe(event, proxy = proxy)
            if (event.action != MotionEvent.ACTION_DOWN || press == null)
                return@intercept chain.proceed()
            val saved = runCatching {
                if (consumer.get(proxy) != null) null
                else callback.get(proxy)?.also { callback.set(proxy, null) }
            }.getOrNull() ?: return@intercept chain.proceed()
            try {
                chain.proceed()
            } finally {
                // 初期化が不成立なら次の入力で純正コールバックを再試行する。
                runCatching { if (consumer.get(proxy) == null) callback.set(proxy, saved) }
            }
        }
        context.intercept(tx, calculate) { chain ->
            val owner = chain.thisObject
            if (owner != null && Looper.myLooper() == main.looper) {
                clear()
                if (runCatching { home(owner) }.getOrDefault(false)) handler = WeakReference(owner)
            }
            chain.proceed()
        }
    }

    fun monitor(event: MotionEvent) {
        observe(event)
    }

    private fun matching(event: MotionEvent): Press? {
        if (Looper.myLooper() != main.looper) return null
        return pending?.takeIf { it.tap.matches(event.downTime, event.deviceId) }
    }

    private fun observe(event: MotionEvent, layer: Any? = null, proxy: Any? = null): Press? {
        if (Looper.myLooper() != main.looper || context.health.bypass) return null
        if (pending == null && handler.get() == null) return null
        val monitor = layer == null && proxy == null
        return runCatching {
            var press = matching(event)
            if (event.action == MotionEvent.ACTION_DOWN) {
                if (proxy != null && handler.get()?.let { inputProxy.get(it) } !== proxy) return null
                if (press == null) {
                    val owner = handler.get() ?: return null
                    press = begin(owner, event, layer) ?: return null
                }
                if (layer != null && layer !== press.layer) return null
                if (!monitor) {
                    press.tap.confirmHomeDown()
                    if (!press.same) ConcurrentCloseOpenController.noteClosingIconTouchDown()
                }
            }
            val active = press ?: return null
            if (layer != null && layer !== active.layer) return null
            val tap = active.tap
            tap.checkPointer(event.pointerCount, event.getPointerId(0))
            when (event.actionMasked) {
                MotionEvent.ACTION_CANCEL -> tap.cancelDelivery(monitor)
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> tap.cancel()
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - event.x
                    val dy = event.rawY - event.y
                    for (i in 0 until event.historySize) {
                        tap.sample(event.getHistoricalX(i) + dx, event.getHistoricalY(i) + dy)
                    }
                    tap.sample(event.rawX, event.rawY)
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (event.flags and MotionEvent.FLAG_CANCELED != 0) tap.cancel()
                        tap.up(event.eventTime)
                    }
                }
            }
            if (tap.ready() && !active.scheduled) {
                active.scheduled = true
                main.post { dispatch(active) }
            }
            active
        }.getOrElse {
            pending?.tap?.cancel()
            context.logWarn("ホーム復帰中の入力判定を中止しました (${it.javaClass.simpleName})")
            null
        }
    }

    private fun begin(owner: Any, event: MotionEvent, source: Any?): Press? {
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || event.pointerCount != 1 ||
            ParallelLaunchController.hasActiveSession() || !closing(owner)) return null
        val activity = container.get(owner) as? Activity ?: return null
        val layer = finder.layer(activity)
        if (source != null && source !== layer || getDisplayId.invoke(event) != layer.display?.displayId) return null
        val icon = finder.find(layer, activity, event.rawX, event.rawY)
        if (icon == null) {
            context.logInfo("CONCURRENT_TOUCH_DOWN_MISS")
            return null
        }
        val same = sameTask(owner, icon)
        if (!same && !parallel()) return null
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        // 純正の長押しヘルパーはシステム設定の四分の三で発火する。
        val timeout = ViewConfiguration.getLongPressTimeout() * 3L / 4L
        val tap = ClosingIconTap(event.downTime, event.deviceId, event.getPointerId(0),
            event.rawX, event.rawY, slop, timeout)
        main.removeCallbacks(expire)
        main.postDelayed(expire, timeout + 500L)
        context.logInfo("CONCURRENT_TOUCH_DOWN_ICON_HIT same=$same")
        return Press(activity, layer, icon, same, tap).also { pending = it }
    }

    private fun dispatch(press: Press) {
        if (pending !== press || context.health.bypass || ParallelLaunchController.retired ||
            press.owner.isDestroyed || press.owner.isFinishing || !press.view.isAttachedToWindow ||
            press.view.tag !== press.item || !press.view.isEnabled || !press.tap.claim()) return
        // 純正リスナー経由で分割表示、無効な項目、同一タスク保留の判定を維持する。
        clicking = press
        try {
            press.view.performClick()
        } catch (error: Throwable) {
            context.logWarn("ホーム復帰中のクリックを中止しました (${error.javaClass.simpleName})")
        } finally {
            clicking = null
        }
    }
}
