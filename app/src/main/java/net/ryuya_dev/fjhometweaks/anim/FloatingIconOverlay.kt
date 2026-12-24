package net.ryuya_dev.fjhometweaks.anim

import android.animation.Animator
import android.content.ContextWrapper
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/** 純正のアイコン描画だけを借り、タッチ処理と終了通知は起動セッションが所有する。 */
internal class FloatingIconOverlay
private constructor(
    private val api: Api,
    private val icon: View,
    private val dragLayer: ViewGroup,
) {
    private val location = IntArray(2)
    private val local = RectF()
    private var ended = false
    private var lastProgress = Float.NaN
    private var lastAlpha = Float.NaN
    private var lastCorner = Float.NaN

    fun draw(
        u: Float,
        alpha: Float,
        fadeEnd: Float,
        bounds: RectF,
        corner: Float,
        home: Rect,
        scale: Float,
    ): Boolean {
        if (scale <= 0f || !scale.isFinite()) return false
        if (u > fadeEnd) {
            if (icon.visibility == View.INVISIBLE) return false
            icon.visibility = View.INVISIBLE
            return true
        }
        // アイコンもホームのサーフェスに載るので、変換を逆にたどってからローカル座標に戻す。
        dragLayer.getLocationOnScreen(location)
        val inverse = 1f / scale
        val cx = home.exactCenterX()
        val cy = home.exactCenterY()
        val left = scaleAboutCenter(bounds.left, cx, inverse) - location[0]
        val top = scaleAboutCenter(bounds.top, cy, inverse) - location[1]
        val right = scaleAboutCenter(bounds.right, cx, inverse) - location[0]
        val bottom = scaleAboutCenter(bounds.bottom, cy, inverse) - location[1]
        val localCorner = corner * inverse
        if (
            icon.visibility == View.VISIBLE &&
                lastProgress == u &&
                lastAlpha == alpha &&
                lastCorner == localCorner &&
                local.left == left &&
                local.top == top &&
                local.right == right &&
                local.bottom == bottom
        )
            return false
        if (icon.visibility != View.VISIBLE) icon.visibility = View.VISIBLE
        local.set(left, top, right, bottom)
        lastProgress = u
        lastAlpha = alpha
        lastCorner = localCorner
        LaunchMethods.updateIcon(api.update, icon, alpha, local, u, localCorner)
        return true
    }

    fun close() {
        if (ended) return
        ended = true
        runCatching { api.end.invoke(icon, null as Any?) }
            .onFailure {
                (icon.parent as? ViewGroup)?.removeView(icon)
                Log.w(TweaksConfig.LOG_TAG, "純正アイコンを終了できませんでした", it)
            }
    }

    private class Api(val loader: ClassLoader) {
        val launcher = loader.loadClass("com.android.launcher3.Launcher")
        val item = loader.loadClass("com.android.launcher3.model.data.ItemInfo")
        private val type = loader.loadClass("com.android.launcher3.views.FloatingIconView")
        private val scalar = Float::class.javaPrimitiveType!!
        private val flag = Boolean::class.javaPrimitiveType!!
        val dragLayer = launcher.getMethod("getDragLayer")
        val create =
            type.getMethod(
                "getFloatingIconView",
                launcher,
                View::class.java,
                View::class.java,
                View::class.java,
                flag,
                RectF::class.java,
                flag,
            )
        val listener = type.getDeclaredField("mListenerView").apply { isAccessible = true }
        val setListener =
            listener.type.getDeclaredMethod("setListener", Runnable::class.java).apply {
                isAccessible = true
            }
        val end = type.getMethod("onAnimationEnd", Animator::class.java)
        val update =
            checkNotNull(
                LaunchMethods.lookup(
                    type,
                    "update",
                    View::class.java,
                    Void.TYPE,
                    scalar,
                    RectF::class.java,
                    scalar,
                    scalar,
                    scalar,
                    flag,
                )
            )
    }

    companion object {
        @Volatile private var cached: Api? = null
        @Volatile private var unavailable: ClassLoader? = null

        fun create(source: View): FloatingIconOverlay? {
            if (Looper.myLooper() != Looper.getMainLooper() || !source.isAttachedToWindow) return null
            val loader = source.context.classLoader
            if (loader === unavailable) return null
            val api =
                cached?.takeIf { it.loader === loader }
                    ?: runCatching { Api(loader) }
                        .onFailure { unavailable = loader }
                        .getOrNull()
                        ?.also { cached = it }
                    ?: return null
            if (!api.item.isInstance(source.tag)) return null
            var overlay: FloatingIconOverlay? = null
            return runCatching {
                    var launcher = source.context
                    while (!api.launcher.isInstance(launcher)) {
                        launcher = (launcher as? ContextWrapper)?.baseContext ?: return null
                    }
                    val dragLayer = api.dragLayer.invoke(launcher) as ViewGroup
                    if (dragLayer.rootView !== source.rootView) return null
                    val icon =
                        api.create.invoke(null, launcher, source, null, null, true, RectF(), true)
                            as View
                    overlay = FloatingIconOverlay(api, icon, dragLayer)
                    val listener = api.listener.get(icon) as? View
                    if (listener != null) {
                        try {
                            api.setListener.invoke(listener, null as Any?)
                        } finally {
                            (listener.parent as? ViewGroup)?.removeView(listener)
                        }
                    }
                    overlay
                }
                .onFailure {
                    overlay?.close()
                    Log.w(TweaksConfig.LOG_TAG, "純正アイコンを生成できないため透明度で描画します", it)
                }
                .getOrNull()
        }
    }
}
