package net.ryuya_dev.fjhometweaks.anim

import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.max
import kotlin.math.pow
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
        icon: RectF,
        bounds: Rect,
        p: Float,
        offsetX: Float,
        offsetY: Float,
        scrubbing: Boolean,
    ) {
        val iconW = icon.width().coerceAtLeast(1f)
        val iconH = icon.height().coerceAtLeast(1f)
        val fullW = bounds.width().toFloat().coerceAtLeast(1f)
        val fullH = bounds.height().toFloat().coerceAtLeast(1f)
        val drawnWidth = lerp(iconW, fullW, p)
        val aspect = lerp(iconH / iconW, fullH / fullW, lerp(p, p * p, 0.35f))
        val drawnHeight =
            if (p == 1f) fullH else (drawnWidth * aspect).coerceIn(minOf(iconH, fullH), fullH)
        val offsetScale = if (scrubbing) 1f else smoothstep(0f, 0.45f, p)
        val centerX =
            lerp(icon.centerX(), bounds.exactCenterX(), horizontalProgress(p)) +
                offsetX * offsetScale
        val centerY = lerp(icon.centerY(), bounds.exactCenterY(), p) + offsetY * offsetScale
        screenRect.set(
            centerX - drawnWidth / 2f,
            centerY - drawnHeight / 2f,
            centerX + drawnWidth / 2f,
            centerY + drawnHeight / 2f,
        )
    }

    fun mapToSurface(bounds: Rect, rootOffsetX: Int, rootOffsetY: Int) {
        mapCrop(
            bounds.width().coerceAtLeast(1),
            bounds.height().coerceAtLeast(1),
            screenRect.width(),
            screenRect.height(),
        ) { left, top, width, height, factor ->
            scale = factor
            crop.set(left, top, left + width, top + height)
            posX = screenRect.centerX() - crop.exactCenterX() * factor - rootOffsetX
            posY = screenRect.top - rootOffsetY
        }
    }
}

internal inline fun mapCrop(
    width: Int,
    height: Int,
    drawnWidth: Float,
    drawnHeight: Float,
    set: (Int, Int, Int, Int, Float) -> Unit,
) {
    val scale = max(drawnWidth / width, drawnHeight / height).coerceAtLeast(0.01f)
    val cropW = (drawnWidth / scale).roundToInt().coerceIn(1, width)
    val cropH = (drawnHeight / scale).roundToInt().coerceIn(1, height)
    set(((width - cropW) * 0.5f).roundToInt(), 0, cropW, cropH, scale)
}

internal fun horizontalProgress(p: Float) = 1f - (1f - p).pow(1.30f)

internal fun scaleAboutCenter(value: Float, center: Float, scale: Float) =
    center + (value - center) * scale

internal fun scaleRectAboutCenter(icon: Rect, anchorBounds: Rect, scale: Float, out: RectF) {
    val cx = anchorBounds.exactCenterX()
    val cy = anchorBounds.exactCenterY()
    out.set(
        scaleAboutCenter(icon.left.toFloat(), cx, scale),
        scaleAboutCenter(icon.top.toFloat(), cy, scale),
        scaleAboutCenter(icon.right.toFloat(), cx, scale),
        scaleAboutCenter(icon.bottom.toFloat(), cy, scale),
    )
}

internal fun shadowRadius(maximum: Float, p: Float) =
    maximum * smoothstep(0.02f, 0.18f, p) * (1f - smoothstep(0.84f, 0.99f, p))

internal fun lerp(from: Float, to: Float, p: Float) = from + (to - from) * p

internal fun smoothstep(start: Float, end: Float, value: Float): Float {
    val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun homeScaleFor(progress: Float) = lerp(1f, 0.95f, progress)

private const val APP_OPAQUE_PROGRESS = 0.17f
internal const val ICON_FADE_END = 0.22f

internal fun openingAlpha(p: Float, hasOverlay: Boolean) =
    if (hasOverlay) smoothstep(0.04f, APP_OPAQUE_PROGRESS, p) else smoothstep(0.01f, 0.12f, p)

/** 上層のアプリが不透明になってから下層のアイコンを消し、逆再生でも背景を透かさない。 */
internal fun overlayAlpha(p: Float) = 1f - smoothstep(APP_OPAQUE_PROGRESS, ICON_FADE_END, p)

internal fun exitAlpha(fromAlpha: Float, fraction: Float) =
    fromAlpha * (1f - smoothstep(0.35f, 0.94f, fraction))

/** 退出位置は三次減速で戻し、ホームの縮尺は切替時の値から滑らかに解放する。 */
internal class ExitMotion(
    progress: Float,
    private val initialHomeProgress: Float,
    private val previousFrameNanos: Long,
) {
    private val durationNanos = (190f + 100f * progress) * 1_000_000f
    private var startTimeNanos = -1L
    var fraction = 0f
        private set

    val remaining
        get() = (1f - fraction) * (1f - fraction) * (1f - fraction)

    fun advance(frameTimeNanos: Long): Float {
        // 起動待ちで停止していた区間は含めず、切替後の最初の描画時刻から計測する。
        if (frameTimeNanos <= previousFrameNanos) return initialHomeProgress
        if (startTimeNanos < 0L) startTimeNanos = frameTimeNanos
        fraction = ((frameTimeNanos - startTimeNanos) / durationNanos).coerceIn(fraction, 1f)
        return initialHomeProgress * (1f - smoothstep(0f, 1f, fraction))
    }
}
