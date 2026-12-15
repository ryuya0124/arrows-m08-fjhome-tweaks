package net.ryuya_dev.fjhometweaks.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.google.android.material.R.attr
import com.google.android.material.color.MaterialColors
import net.ryuya_dev.fjhometweaks.config.AnimationParams

/** 横軸は経過時間、縦軸は位置。制御点が上端を超えるときは表示域を広げる。 */
internal class BezierPreviewView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val grid = MaterialColors.getColor(this, attr.colorOutlineVariant)
    private val control = MaterialColors.getColor(this, attr.colorTertiary)
    private val curve = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    var params = AnimationParams.DEFAULT
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = 20f * density
        val right = width - left
        val top = 16f * density
        val bottom = height - 8f * density
        val span = (bottom - top) / maxOf(1f, params.openBezierY1, params.openBezierY2)
        val end = bottom - span
        val x1 = left + params.openBezierX1 * (right - left)
        val y1 = bottom - params.openBezierY1 * span
        val x2 = left + params.openBezierX2 * (right - left)
        val y2 = bottom - params.openBezierY2 * span

        paint.style = Paint.Style.STROKE
        paint.color = grid
        paint.strokeWidth = density
        for (index in 0..4) {
            val x = left + (right - left) * index / 4f
            val y = bottom - span * index / 4f
            canvas.drawLine(x, bottom, x, end, paint)
            canvas.drawLine(left, y, right, y, paint)
        }
        canvas.drawLine(left, bottom, right, end, paint)
        paint.color = control
        paint.strokeWidth = 1.5f * density
        canvas.drawLine(left, bottom, x1, y1, paint)
        canvas.drawLine(right, end, x2, y2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f * density
        paint.color = curve
        path.rewind()
        path.moveTo(left, bottom)
        path.cubicTo(x1, y1, x2, y2, right, end)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.color = control
        canvas.drawCircle(x1, y1, 4f * density, paint)
        canvas.drawCircle(x2, y2, 4f * density, paint)
    }
}
