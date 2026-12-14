package net.ryuya_dev.fjhometweaks.anim

import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.max
import kotlin.math.roundToInt

/** 画面上の描画矩形と、それを実現するサーフェス座標のクロップ・移動量。 */
internal class LaunchFrame {
    val screenRect = RectF()
    val crop = Rect()
    var scale = 1f
        private set

    var posX = 0f
        private set

    var posY = 0f
        private set

    fun open(
        icon: Rect,
        bounds: Rect,
        p: Float,
        offsetX: Float,
        offsetY: Float,
        scrubbing: Boolean,
    ) {
        val iconW = icon.width().toFloat().coerceAtLeast(1f)
        val iconH = icon.height().toFloat().coerceAtLeast(1f)
        val fullW = bounds.width().toFloat().coerceAtLeast(1f)
        val fullH = bounds.height().toFloat().coerceAtLeast(1f)
        val drawnWidth = lerp(iconW, fullW, p)
        val aspect = lerp(iconH / iconW, fullH / fullW, (p * p).coerceIn(0f, 1f))
        val drawnHeight =
            if (p == 1f) fullH else (drawnWidth * aspect).coerceIn(minOf(iconH, fullH), fullH)
        val offsetScale = if (scrubbing) 1f else smoothstep(0f, 0.45f, p)
        val centerX = lerp(icon.exactCenterX(), bounds.exactCenterX(), p) + offsetX * offsetScale
        val centerY = lerp(icon.exactCenterY(), bounds.exactCenterY(), p) + offsetY * offsetScale
        screenRect.set(
            centerX - drawnWidth / 2f,
            centerY - drawnHeight / 2f,
            centerX + drawnWidth / 2f,
            centerY + drawnHeight / 2f,
        )
    }

    fun mapToSurface(bounds: Rect, rootOffsetX: Int, rootOffsetY: Int) {
        val width = bounds.width().coerceAtLeast(1)
        val height = bounds.height().coerceAtLeast(1)
        scale = max(screenRect.width() / width, screenRect.height() / height).coerceAtLeast(0.01f)
        val cropW = (screenRect.width() / scale).roundToInt().coerceIn(1, width)
        val cropH = (screenRect.height() / scale).roundToInt().coerceIn(1, height)
        val left = ((width - cropW) * 0.5f).roundToInt().coerceIn(0, width - cropW)
        val top = ((height - cropH) * 0.25f).roundToInt().coerceIn(0, height - cropH)
        crop.set(left, top, left + cropW, top + cropH)
        posX = screenRect.centerX() - crop.exactCenterX() * scale - rootOffsetX
        posY = screenRect.centerY() - crop.exactCenterY() * scale - rootOffsetY
    }
}

internal fun lerp(from: Float, to: Float, p: Float) = from + (to - from) * p

internal fun smoothstep(start: Float, end: Float, value: Float): Float {
    val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
