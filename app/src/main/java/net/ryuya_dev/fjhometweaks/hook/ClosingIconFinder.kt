package net.ryuya_dev.fjhometweaks.hook

import android.app.Activity
import android.appwidget.AppWidgetHostView
import android.graphics.Matrix
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup

/** ホーム復帰中だけ、現在のページとドック、または手前のフォルダ内のセルを調べる。 */
internal class ClosingIconFinder(loader: ClassLoader) {
    private val launcher = loader.loadClass("com.android.launcher3.Launcher")
    private val bubble = loader.loadClass("com.android.launcher3.BubbleTextView")
    private val itemType = loader.loadClass("com.android.launcher3.model.data.ItemInfo").getField("itemType")
    private val folder = loader.loadClass("com.android.launcher3.folder.Folder")
    private val floating = loader.loadClass("com.android.launcher3.AbstractFloatingView")
    private val listener = loader.loadClass("com.android.launcher3.views.ListenerView")
    private val isOpen = floating.getMethod("isOpen")
    private val content = folder.getMethod("getContent")
    private val dragLayer = launcher.getMethod("getDragLayer")
    private val workspace = launcher.getMethod("getWorkspace")
    private val hotseat = launcher.getMethod("getHotseat")
    private val pager = loader.loadClass("com.android.launcher3.PagedView")
    private val currentPage = pager.getMethod("getCurrentPage")
    private val changingPage = pager.getMethod("isPageInTransition")
    private val pageAt = pager.getMethod("getPageAt", Int::class.javaPrimitiveType)
    private val children = loader.loadClass("com.android.launcher3.CellLayout").getMethod("getShortcutsAndWidgets")

    fun layer(owner: Activity) = dragLayer.invoke(owner) as ViewGroup

    fun find(layer: ViewGroup, owner: Activity, x: Float, y: Float): View? {
        if (!layer.isAttachedToWindow || !layer.isShown) return null
        // ドラッグ層自体が縮小中でも、静止時の座標はウィンドウ原点から求める。
        val root = layer.rootView
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        val screen = TapBounds(origin[0].toFloat(), origin[1].toFloat(),
            (origin[0] + root.width).toFloat(), (origin[1] + root.height).toFloat())
        if (!screen.contains(x, y)) return null

        val overlay = (layer.childCount - 1 downTo 0).asSequence().map(layer::getChildAt).firstOrNull {
            floating.isInstance(it) && !listener.isInstance(it) && isOpen.invoke(it) == true
        }
        if (overlay != null && !folder.isInstance(overlay)) return null
        val pages = if (overlay == null) workspace.invoke(owner) else content.invoke(overlay)
        if (pages == null || changingPage.invoke(pages) == true) return null
        val page = pageAt.invoke(pages, currentPage.invoke(pages)) ?: return null
        val hit = ClosingIconHit<View>(x, y)
        val matrix = Matrix()
        val rect = RectF()
        val location = IntArray(2)
        fun scan(cell: Any) {
            val grid = children.invoke(cell) as? ViewGroup ?: return
            for (index in grid.childCount - 1 downTo 0) {
                val view = grid.getChildAt(index)
                if (!view.isAttachedToWindow || view.visibility != View.VISIBLE ||
                    view.width <= 0 || view.height <= 0) continue
                var left = origin[0]
                var top = origin[1]
                var alpha = 1f
                var child = view
                while (child !== root) {
                    val parent = child.parent as? View ?: break
                    // ページのスクロールは残し、アニメーションの移動量と縮尺だけを除く。
                    left += child.left - parent.scrollX
                    top += child.top - parent.scrollY
                    alpha *= child.alpha
                    if (child.visibility == View.GONE ||
                        (child.visibility == View.INVISIBLE && (overlay != null || child.alpha >= 0.01f))) break
                    child = parent
                }
                if (child !== root) continue
                matrix.reset()
                view.transformMatrixToGlobal(matrix)
                rect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
                matrix.mapRect(rect)
                view.getLocationOnScreen(location)
                val current = TapBounds(location[0].toFloat(), location[1].toFloat(),
                    location[0] + rect.width(), location[1] + rect.height())
                val layout = TapBounds(left.toFloat(), top.toFloat(),
                    (left + view.width).toFloat(), (top + view.height).toFloat())
                val tag = view.tag
                // フォルダの表紙やウィジェットの子孫へは降りない。ラベルと余白もセルに含める。
                val app = view !is AppWidgetHostView && bubble.isInstance(view) && view.isEnabled &&
                    view.hasOnClickListeners() && itemType.declaringClass.isInstance(tag) && itemType.getInt(tag) == 0
                hit.consider(if (app) view else null, current, layout, alpha)
            }
        }
        if (overlay == null) hotseat.invoke(owner)?.let(::scan)
        scan(page)
        return hit.result()
    }
}
