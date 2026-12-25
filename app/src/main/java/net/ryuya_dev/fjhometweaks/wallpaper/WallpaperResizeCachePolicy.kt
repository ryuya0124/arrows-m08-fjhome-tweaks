package net.ryuya_dev.fjhometweaks.wallpaper

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 壁紙サーフェスの向き分類。
 */
internal enum class WallpaperSurfaceOrientation {
    PORTRAIT,
    LANDSCAPE,
    SQUARE,
}

/**
 * CenterCrop 描画時の元画像切り出し矩形を表す純粋な整数矩形。
 */
internal data class WallpaperCropSourceRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * キャッシュ済み壁紙の識別メタデータ。
 */
internal data class WallpaperBitmapKey(
    val identityHash: Int,
    val generationId: Int,
    val width: Int,
    val height: Int,
    // 呼び出し側が描画直後に Rect を再利用しても、同じ切り出しを再現できる。
    val source: WallpaperCropSourceRect = WallpaperCropSourceRect(0, 0, width, height),
) {
    fun cropFor(targetWidth: Int, targetHeight: Int) = WallpaperResizeCachePolicy.computeCenterCropSrcRect(
        source.left, source.top, source.right, source.bottom, targetWidth, targetHeight,
    )
}

/**
 * ライブ壁紙のサーフェスサイズ変更（横向き↔縦向き回転など）に伴う一時的な黒塗りフレームを
 * キャッシュ壁紙で代替するタイミングと幾何計算を管理する純粋ロジック。
 *
 * `MultiplePictureWallpaper` は `onSurfaceChanged` によるサイズ変化を検知した瞬間に
 * ページキャッシュを破棄し、非同期再デコードが完了するまでの 400〜600ms の間
 * `canvas.drawColor(Color.BLACK)` を描画し続ける。
 * 本ポリシーはサイズ変更直後の猶予時間内かつ実ビットマップ未描画の単色フレームのみを
 * フォールバック対象とすることで、意図的な単色壁紙や通常描画には一切干渉しない。
 */
internal class WallpaperResizeCachePolicy(
    private val fallbackWindowMs: Long = DEFAULT_FALLBACK_WINDOW_MS,
) {
    private var lastSurfaceWidth: Int = 0
    private var lastSurfaceHeight: Int = 0
    private var lastRealBitmapWidth: Int = 0
    private var lastRealBitmapHeight: Int = 0
    private var fallbackDeadlineMs: Long = 0L
    internal var blackFallbackStreakStartMs: Long = 0L
        private set

    /**
     * `WallpaperService.Engine.onSurfaceChanged` でサーフェス寸法が変化した際に呼び出す。
     *
     * 直前の寸法から変化していた場合、再デコード完了までの猶予ウィンドウを開く。
     */
    fun onSurfaceChanged(width: Int, height: Int, nowMs: Long) {
        if (width <= 1 || height <= 1) return
        val changed = lastSurfaceWidth > 0 && lastSurfaceHeight > 0 &&
            (lastSurfaceWidth != width || lastSurfaceHeight != height)
        lastSurfaceWidth = width
        lastSurfaceHeight = height
        if (changed) {
            blackFallbackStreakStartMs = 0L
            fallbackDeadlineMs = nowMs + fallbackWindowMs
        }
    }

    /** サイズ変更通知のない回転も拾う。同じ寸法の黒フレームで猶予を延長しない。 */
    fun onFrameStarted(canvasWidth: Int, canvasHeight: Int, nowMs: Long) {
        onSurfaceChanged(canvasWidth, canvasHeight, nowMs)
    }

    /**
     * 実ビットマップが描画されたことを記録し、現在サイズに対するフォールバック猶予を終了する。
     */
    fun onRealBitmapDrawn(canvasWidth: Int, canvasHeight: Int) {
        if (canvasWidth <= 1 || canvasHeight <= 1) return
        lastSurfaceWidth = canvasWidth
        lastSurfaceHeight = canvasHeight
        lastRealBitmapWidth = canvasWidth
        lastRealBitmapHeight = canvasHeight
        fallbackDeadlineMs = 0L
        blackFallbackStreakStartMs = 0L
    }

    /** 黒塗り用の救済期間とは分け、回転後の再デコードを待つ間だけ旧画像を許す。 */
    fun mayReplaceStretchedDraw(width: Int, height: Int, nowMs: Long) =
        lastSurfaceWidth == width && lastSurfaceHeight == height && fallbackDeadlineMs > 0L &&
            nowMs in (fallbackDeadlineMs - fallbackWindowMs)..fallbackDeadlineMs

    /**
     * `drawBitmap` が呼ばれず `drawColor` 等のみで終了したフレームに対して、
     * キャッシュ壁紙によるフォールバック描画を行うべきかを判定する。
     *
     * サイズ変更直後の猶予ウィンドウ内はもちろん、一度実ビットマップを描画した写真壁紙エンジンが
     * 回転後の遅延再デコードやリレイアウト等で突然不透明な黒塗りクリア（[isOpaqueBlackColor]）だけを
     * 提出した場合も、最大 [fallbackWindowMs] の間はキャッシュ壁紙で暗転を防ぐ。
     */
    fun shouldUseFallback(
        canvasWidth: Int,
        canvasHeight: Int,
        nowMs: Long,
        isOpaqueBlackColor: Boolean = false,
    ): Boolean {
        if (canvasWidth <= 1 || canvasHeight <= 1) return false
        if (lastRealBitmapWidth <= 0 || lastRealBitmapHeight <= 0) return false
        // 回転後の猶予が切れたら、次の実描画まで黒塗り用の別の猶予を開始しない。
        if (fallbackDeadlineMs > 0L) return nowMs <= fallbackDeadlineMs
        if (!isOpaqueBlackColor) {
            blackFallbackStreakStartMs = 0L
            return false
        }
        if (blackFallbackStreakStartMs == 0L) {
            blackFallbackStreakStartMs = nowMs
        }
        return (nowMs - blackFallbackStreakStartMs) <= fallbackWindowMs
    }

    /**
     * サーフェス破棄時に内部状態を初期化する。
     */
    fun reset() {
        lastSurfaceWidth = 0
        lastSurfaceHeight = 0
        lastRealBitmapWidth = 0
        lastRealBitmapHeight = 0
        fallbackDeadlineMs = 0L
        blackFallbackStreakStartMs = 0L
    }

    companion object {
        /** サイズ変更後の非同期再デコードをカバーするフォールバック有効時間（ミリ秒）。 */
        internal const val DEFAULT_FALLBACK_WINDOW_MS: Long = 2_500L

        /** 画面全体壁紙としてキャッシュ対象とみなす最小カバー率。 */
        private const val MIN_COVERAGE_RATIO: Float = 0.85f

        /** フル画面描画とみなす端オフセット許容割合。 */
        private const val MAX_EDGE_OFFSET_RATIO: Float = 0.08f

        /** フェード途中画像を除外するための最小不透明度。 */
        private const val MIN_OPAQUE_ALPHA: Int = 230

        /** 引き伸ばし歪みと判定するアスペクト比乖離のしきい値。 */
        internal const val MAX_ASPECT_RATIO_DISTORTION: Double = 1.25

        /**
         * ARGB 色値が再デコード中の黒画面クリア（不透明な黒系）に該当するかを判定する。
         */
        fun isOpaqueBlackColor(color: Int): Boolean {
            val alpha = (color ushr 24) and 0xFF
            val red = (color ushr 16) and 0xFF
            val green = (color ushr 8) and 0xFF
            val blue = color and 0xFF
            return alpha >= 240 && red <= 16 && green <= 16 && blue <= 16
        }

        /**
         * 幅と高さからサーフェスの向き分類を返す。
         */
        fun classifyOrientation(width: Int, height: Int): WallpaperSurfaceOrientation = when {
            width < height -> WallpaperSurfaceOrientation.PORTRAIT
            width > height -> WallpaperSurfaceOrientation.LANDSCAPE
            else -> WallpaperSurfaceOrientation.SQUARE
        }

        /**
         * 元領域と描画先領域のアスペクト比が大きく乖離し、そのまま描画すると縦横歪みが生じるかを判定する。
         */
        fun isAspectRatioDistorted(
            srcWidth: Double,
            srcHeight: Double,
            dstWidth: Double,
            dstHeight: Double,
        ): Boolean {
            if (
                !srcWidth.isFinite() ||
                !srcHeight.isFinite() ||
                !dstWidth.isFinite() ||
                !dstHeight.isFinite() ||
                srcWidth <= 1.0 ||
                srcHeight <= 1.0 ||
                dstWidth <= 1.0 ||
                dstHeight <= 1.0
            ) {
                return false
            }
            val srcAspect = srcWidth / srcHeight
            val dstAspect = dstWidth / dstHeight
            val ratio = max(srcAspect / dstAspect, dstAspect / srcAspect)
            return ratio > MAX_ASPECT_RATIO_DISTORTION
        }

        /**
         * 描画先領域がキャンバス全面を覆う壁紙描画かどうかを判定する（不透明度を問わない幾何判定）。
         */
        fun isFullScreenDestination(
            canvasWidth: Int,
            canvasHeight: Int,
            dstLeft: Float,
            dstTop: Float,
            dstRight: Float,
            dstBottom: Float,
        ): Boolean {
            if (canvasWidth <= 1 || canvasHeight <= 1) return false
            if (!dstLeft.isFinite() || !dstTop.isFinite() ||
                !dstRight.isFinite() || !dstBottom.isFinite()
            ) return false
            val dstWidth = dstRight - dstLeft
            val dstHeight = dstBottom - dstTop
            if (dstWidth < canvasWidth * MIN_COVERAGE_RATIO || dstHeight < canvasHeight * MIN_COVERAGE_RATIO) {
                return false
            }
            val maxOffsetX = canvasWidth * MAX_EDGE_OFFSET_RATIO
            val maxOffsetY = canvasHeight * MAX_EDGE_OFFSET_RATIO
            return abs(dstLeft) <= maxOffsetX && abs(dstTop) <= maxOffsetY
        }

        /**
         * `drawBitmap` の描画先矩形と不透明度から、キャッシュに保存すべきフル画面壁紙か判定する。
         *
         * ページスワイプ途中のオフセット画像や半透明フェード途中の画像を除外し、
         * 安定した壁紙フレームのみをキャッシュする。
         */
        fun isFullScreenWallpaperCandidate(
            canvasWidth: Int,
            canvasHeight: Int,
            dstLeft: Float,
            dstTop: Float,
            dstRight: Float,
            dstBottom: Float,
            paintAlpha: Int,
        ): Boolean {
            if (paintAlpha < MIN_OPAQUE_ALPHA) return false
            return isFullScreenDestination(
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
                dstLeft = dstLeft,
                dstTop = dstTop,
                dstRight = dstRight,
                dstBottom = dstBottom,
            )
        }

        /**
         * ターゲット領域とアスペクト比が歪みなく一致するキャッシュ候補のみを選択する。
         *
         * 回転直後にアプリ本体が古い向きのビットマップを新しい向きのキャンバス全面へ
         * 引き伸ばし描画しようとした際、新向きに一致する正常キャッシュへ差し替えるために使用する。
         */
        fun <T> selectAspectMatchingCandidate(
            targetWidth: Int,
            targetHeight: Int,
            portrait: Pair<T, Pair<Int, Int>>?,
            landscape: Pair<T, Pair<Int, Int>>?,
            square: Pair<T, Pair<Int, Int>>?,
        ): T? {
            if (targetWidth <= 1 || targetHeight <= 1) return null
            val slots = listOfNotNull(portrait, landscape, square)
            if (slots.isEmpty()) return null

            // 1. 寸法完全一致を最優先する。
            for ((candidate, size) in slots) {
                if (size.first == targetWidth && size.second == targetHeight) {
                    return candidate
                }
            }

            // 2. アスペクト比歪みのないスロットを優先する。
            for ((candidate, size) in slots) {
                if (
                    !isAspectRatioDistorted(
                        srcWidth = size.first.toDouble(),
                        srcHeight = size.second.toDouble(),
                        dstWidth = targetWidth.toDouble(),
                        dstHeight = targetHeight.toDouble(),
                    )
                ) {
                    return candidate
                }
            }
            return null
        }

        /**
         * ターゲット寸法に対して最適なフォールバック候補スロットを選択する。
         *
         * 優先順位:
         * 1. 寸法が完全一致するスロット（縦向き復帰時はピクセル完全一致で復元できる）
         * 2. ターゲットと同じ向きのスロット
         * 3. 直前に正常描画されたスロット（異向きの場合は CenterCrop で描画する）
         * 4. 残存する任意の有効スロット
         */
        fun <T> selectFallbackCandidate(
            targetWidth: Int,
            targetHeight: Int,
            portrait: Pair<T, Pair<Int, Int>>?,
            landscape: Pair<T, Pair<Int, Int>>?,
            square: Pair<T, Pair<Int, Int>>?,
            latestOrientation: WallpaperSurfaceOrientation?,
        ): T? {
            if (targetWidth <= 1 || targetHeight <= 1) return null
            val slots = listOfNotNull(portrait, landscape, square)
            if (slots.isEmpty()) return null

            // 1. 寸法完全一致を最優先する。
            for ((candidate, size) in slots) {
                if (size.first == targetWidth && size.second == targetHeight) {
                    return candidate
                }
            }

            // 2. 同じ向きのスロットを優先する。
            val targetOrientation = classifyOrientation(targetWidth, targetHeight)
            val sameOrientation = when (targetOrientation) {
                WallpaperSurfaceOrientation.PORTRAIT -> portrait?.first
                WallpaperSurfaceOrientation.LANDSCAPE -> landscape?.first
                WallpaperSurfaceOrientation.SQUARE -> square?.first
            }
            if (sameOrientation != null) return sameOrientation

            // 3. 最後に正常描画された向きのスロットを使う。
            val latest = when (latestOrientation) {
                WallpaperSurfaceOrientation.PORTRAIT -> portrait?.first
                WallpaperSurfaceOrientation.LANDSCAPE -> landscape?.first
                WallpaperSurfaceOrientation.SQUARE -> square?.first
                null -> null
            }
            if (latest != null) return latest

            // 4. 残存する最初の有効スロットへフォールバックする。
            return slots.first().first
        }

        /**
         * アスペクト比を維持したままターゲット全面を覆う CenterCrop 用の元画像切り出し矩形を計算する。
         */
        fun computeCenterCropSrcRect(
            srcWidth: Int,
            srcHeight: Int,
            dstWidth: Int,
            dstHeight: Int,
        ): WallpaperCropSourceRect = computeCenterCropSrcRect(
            srcLeft = 0,
            srcTop = 0,
            srcRight = srcWidth,
            srcBottom = srcHeight,
            dstWidth = dstWidth,
            dstHeight = dstHeight,
        )

        /**
         * 指定された元矩形の内側から、アスペクト比を維持した CenterCrop 切り出し矩形を計算する。
         */
        fun computeCenterCropSrcRect(
            srcLeft: Int,
            srcTop: Int,
            srcRight: Int,
            srcBottom: Int,
            dstWidth: Int,
            dstHeight: Int,
        ): WallpaperCropSourceRect {
            val srcWidth = srcRight - srcLeft
            val srcHeight = srcBottom - srcTop
            if (srcWidth <= 0 || srcHeight <= 0) {
                return WallpaperCropSourceRect(0, 0, 0, 0)
            }
            if (dstWidth <= 0 || dstHeight <= 0 || (srcWidth == dstWidth && srcHeight == dstHeight)) {
                return WallpaperCropSourceRect(srcLeft, srcTop, srcRight, srcBottom)
            }
            val srcAspect = srcWidth.toDouble() / srcHeight.toDouble()
            val dstAspect = dstWidth.toDouble() / dstHeight.toDouble()
            return if (srcAspect > dstAspect) {
                // 元画像の方が横長のため、左右を均等にトリミングする。
                val cropWidth = (srcHeight * dstAspect).roundToInt().coerceIn(1, srcWidth)
                val left = srcLeft + ((srcWidth - cropWidth) / 2).coerceIn(0, srcWidth - cropWidth)
                WallpaperCropSourceRect(left, srcTop, left + cropWidth, srcBottom)
            } else {
                // 元画像の方が縦長のため、上下を均等にトリミングする。
                val cropHeight = (srcWidth / dstAspect).roundToInt().coerceIn(1, srcHeight)
                val top = srcTop + ((srcHeight - cropHeight) / 2).coerceIn(0, srcHeight - cropHeight)
                WallpaperCropSourceRect(srcLeft, top, srcRight, top + cropHeight)
            }
        }
    }
}
