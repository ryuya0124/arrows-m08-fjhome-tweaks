package net.ryuya_dev.fjhometweaks.wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WallpaperResizeCachePolicy] のサイズ変更フォールバック制御、スロット選択、
 * フル画面壁紙判定、および CenterCrop 切り出し計算を検証する単体テスト。
 */
class WallpaperResizeCachePolicyTest {
    @Test
    fun invalidDestinationEdgesNeverCoverTheScreen() {
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            for (edge in 0..3) {
                val (left, top, right, bottom) = floatArrayOf(0f, 0f, 100f, 200f).apply { this[edge] = value }
                assertFalse(WallpaperResizeCachePolicy.isFullScreenDestination(100, 200, left, top, right, bottom))
            }
        }
    }

    @Test
    fun onlyActualSizeChangeClearsBlackStreak() {
        val policy = WallpaperResizeCachePolicy(100L)
        policy.onRealBitmapDrawn(100, 200)
        assertTrue(policy.shouldUseFallback(100, 200, 10L, true))
        policy.onSurfaceChanged(100, 200, 30L)
        assertEquals(10L, policy.blackFallbackStreakStartMs)
        policy.onSurfaceChanged(200, 100, 50L)
        assertEquals(0L, policy.blackFallbackStreakStartMs)
        assertTrue(policy.shouldUseFallback(200, 100, 150L, true))
        assertFalse(policy.shouldUseFallback(200, 100, 151L, true))
    }

    @Test
    fun solidColorWallpaperWithoutPriorBitmapNeverTriggersFallback() {
        val policy = WallpaperResizeCachePolicy(fallbackWindowMs = 2_500L)
        policy.onSurfaceChanged(1440, 3120, nowMs = 1_000L)
        policy.onSurfaceChanged(3120, 1440, nowMs = 1_100L)

        // 一度も実ビットマップを描画していない単色壁紙ではフォールバックを発動しない。
        assertFalse(policy.shouldUseFallback(3120, 1440, nowMs = 1_150L))
    }

    @Test
    fun landscapeToPortraitRotationTriggersFallbackUntilRealBitmapRedraws() {
        val policy = WallpaperResizeCachePolicy(fallbackWindowMs = 2_500L)

        // 縦向きホームで通常描画済み。
        policy.onSurfaceChanged(1440, 3120, nowMs = 1_000L)
        policy.onFrameStarted(1440, 3120, nowMs = 1_010L)
        policy.onRealBitmapDrawn(1440, 3120)
        assertFalse(policy.shouldUseFallback(1440, 3120, nowMs = 1_020L))

        // 横向きスワイプで 3120x1440 へ変化 → 黒塗りフレームにフォールバック発動。
        policy.onSurfaceChanged(3120, 1440, nowMs = 2_000L)
        policy.onFrameStarted(3120, 1440, nowMs = 2_010L)
        assertTrue(policy.shouldUseFallback(3120, 1440, nowMs = 2_010L))

        // 113ms 後に縦向き 1440x3120 へ復帰 → 依然として再デコード中のためフォールバック発動。
        policy.onSurfaceChanged(1440, 3120, nowMs = 2_113L)
        policy.onFrameStarted(1440, 3120, nowMs = 2_120L)
        assertTrue(policy.shouldUseFallback(1440, 3120, nowMs = 2_500L))

        // 400ms 後に再デコード完了して実ビットマップが描画されたら猶予ウィンドウを閉じる。
        policy.onRealBitmapDrawn(1440, 3120)
        assertFalse(policy.shouldUseFallback(1440, 3120, nowMs = 2_550L))
    }

    @Test
    fun delayedOpaqueBlackClearAfterRealBitmapTriggersFallbackUntilWindowExpires() {
        val policy = WallpaperResizeCachePolicy(fallbackWindowMs = 2_500L)
        policy.onRealBitmapDrawn(1440, 3120)

        // 回転完了・1フレーム描画後に遅延再デコードで突然黒塗りフレームが来た場合でもキャッシュへフォールバックする。
        assertTrue(WallpaperResizeCachePolicy.isOpaqueBlackColor(0xFF000000.toInt()))
        assertTrue(WallpaperResizeCachePolicy.isOpaqueBlackColor(0xFF101010.toInt()))
        assertFalse(WallpaperResizeCachePolicy.isOpaqueBlackColor(0xFF336699.toInt()))
        assertFalse(WallpaperResizeCachePolicy.isOpaqueBlackColor(0x00000000))

        assertTrue(policy.shouldUseFallback(1440, 3120, nowMs = 5_000L, isOpaqueBlackColor = true))
        assertTrue(policy.shouldUseFallback(1440, 3120, nowMs = 7_500L, isOpaqueBlackColor = true))
        // 2.5秒以上連続して黒塗りのままなら安全のため介入を打ち切る。
        assertFalse(policy.shouldUseFallback(1440, 3120, nowMs = 7_501L, isOpaqueBlackColor = true))

        // 再度実ビットマップが描画されたら黒連続ストリークをリセットし、次の遅延黒塗りも防げる。
        policy.onRealBitmapDrawn(1440, 3120)
        assertTrue(policy.shouldUseFallback(1440, 3120, nowMs = 10_000L, isOpaqueBlackColor = true))
        // 非黒の単色描画はフォールバックしない。
        assertFalse(policy.shouldUseFallback(1440, 3120, nowMs = 10_050L, isOpaqueBlackColor = false))
    }

    @Test
    fun fallbackExpiresAfterWindowToAvoidMaskingIntentionalBlackout() {
        val policy = WallpaperResizeCachePolicy(fallbackWindowMs = 2_500L)
        policy.onRealBitmapDrawn(1440, 3120)
        policy.onSurfaceChanged(3120, 1440, nowMs = 10_000L)

        assertTrue(policy.shouldUseFallback(3120, 1440, nowMs = 12_500L))
        assertFalse(policy.shouldUseFallback(3120, 1440, nowMs = 12_501L))
    }

    @Test
    fun resetClearsFallbackStateOnSurfaceDestroyed() {
        val policy = WallpaperResizeCachePolicy(fallbackWindowMs = 2_500L)
        policy.onRealBitmapDrawn(1440, 3120)
        policy.onSurfaceChanged(3120, 1440, nowMs = 10_000L)
        assertTrue(policy.shouldUseFallback(3120, 1440, nowMs = 10_100L))

        policy.reset()
        assertFalse(policy.shouldUseFallback(3120, 1440, nowMs = 10_200L))
    }

    @Test
    fun selectFallbackPrefersExactDimensionsThenSameOrientationThenLatest() {
        val portrait = "portrait" to (1440 to 3120)
        val landscape = "landscape" to (3120 to 1440)

        // 縦向き復帰時は縦向きキャッシュが完全一致で選ばれる。
        assertEquals(
            "portrait",
            WallpaperResizeCachePolicy.selectFallbackCandidate(
                targetWidth = 1440,
                targetHeight = 3120,
                portrait = portrait,
                landscape = landscape,
                square = null,
                latestOrientation = WallpaperSurfaceOrientation.LANDSCAPE,
            ),
        )

        // 横向きキャッシュが無い状態での横向き遷移時は、縦向きキャッシュへフォールバックする。
        assertEquals(
            "portrait",
            WallpaperResizeCachePolicy.selectFallbackCandidate(
                targetWidth = 3120,
                targetHeight = 1440,
                portrait = portrait,
                landscape = null,
                square = null,
                latestOrientation = WallpaperSurfaceOrientation.PORTRAIT,
            ),
        )

        // キャッシュがすべて空なら null。
        assertNull(
            WallpaperResizeCachePolicy.selectFallbackCandidate<String>(
                targetWidth = 1440,
                targetHeight = 3120,
                portrait = null,
                landscape = null,
                square = null,
                latestOrientation = null,
            ),
        )
    }

    @Test
    fun computeCenterCropPreservesAspectRatioWithoutStretching() {
        // 縦長 (1440x3120) を横長 (3120x1440) に CenterCrop:
        // dstAspect = 3120/1440 = 2.1667, cropHeight = 1440 / (3120/1440) = 664.6 -> 665
        val portraitToLandscape = WallpaperResizeCachePolicy.computeCenterCropSrcRect(
            srcWidth = 1440,
            srcHeight = 3120,
            dstWidth = 3120,
            dstHeight = 1440,
        )
        assertEquals(0, portraitToLandscape.left)
        assertEquals(1440, portraitToLandscape.right)
        assertEquals(665, portraitToLandscape.height)
        assertEquals((3120 - 665) / 2, portraitToLandscape.top)

        // 横長 (3120x1440) を縦長 (1440x3120) に CenterCrop:
        // dstAspect = 1440/3120, cropWidth = 1440 * (1440/3120) = 665
        val landscapeToPortrait = WallpaperResizeCachePolicy.computeCenterCropSrcRect(
            srcWidth = 3120,
            srcHeight = 1440,
            dstWidth = 1440,
            dstHeight = 3120,
        )
        assertEquals(0, landscapeToPortrait.top)
        assertEquals(1440, landscapeToPortrait.bottom)
        assertEquals(665, landscapeToPortrait.width)
        assertEquals((3120 - 665) / 2, landscapeToPortrait.left)

        // 同一サイズは切り抜きなし。
        val exact = WallpaperResizeCachePolicy.computeCenterCropSrcRect(1440, 3120, 1440, 3120)
        assertEquals(WallpaperCropSourceRect(0, 0, 1440, 3120), exact)
    }

    @Test
    fun fullScreenCandidateRejectsOffsetSlideAndTranslucentFade() {
        // 通常の全面描画は採用する。
        assertTrue(
            WallpaperResizeCachePolicy.isFullScreenWallpaperCandidate(
                canvasWidth = 1440,
                canvasHeight = 3120,
                dstLeft = 0f,
                dstTop = 0f,
                dstRight = 1440f,
                dstBottom = 3120f,
                paintAlpha = 255,
            ),
        )

        // ページスライド途中の大きくズレた描画は除外する。
        assertFalse(
            WallpaperResizeCachePolicy.isFullScreenWallpaperCandidate(
                canvasWidth = 1440,
                canvasHeight = 3120,
                dstLeft = 400f,
                dstTop = 0f,
                dstRight = 1840f,
                dstBottom = 3120f,
                paintAlpha = 255,
            ),
        )

        // フェード途中の半透明描画は除外する。
        assertFalse(
            WallpaperResizeCachePolicy.isFullScreenWallpaperCandidate(
                canvasWidth = 1440,
                canvasHeight = 3120,
                dstLeft = 0f,
                dstTop = 0f,
                dstRight = 1440f,
                dstBottom = 3120f,
                paintAlpha = 128,
            ),
        )
    }

    @Test
    fun aspectRatioDistortionDetects469xStretchAndAllowsMatchedOrientations() {
        // 縦画像 (1440x3120) を横キャンバス (3120x1440) へそのまま引き伸ばす 4.69 倍歪みを検出する。
        assertTrue(
            WallpaperResizeCachePolicy.isAspectRatioDistorted(
                srcWidth = 1440.0,
                srcHeight = 3120.0,
                dstWidth = 3120.0,
                dstHeight = 1440.0,
            ),
        )
        // 横画像 (3120x1440) を縦キャンバス (1440x3120) へ引き伸ばす逆方向の歪みも検出する。
        assertTrue(
            WallpaperResizeCachePolicy.isAspectRatioDistorted(
                srcWidth = 3120.0,
                srcHeight = 1440.0,
                dstWidth = 1440.0,
                dstHeight = 3120.0,
            ),
        )
        // 同一向き・軽微な比率差は歪みとみなさない。
        assertFalse(
            WallpaperResizeCachePolicy.isAspectRatioDistorted(
                srcWidth = 1440.0,
                srcHeight = 3120.0,
                dstWidth = 1440.0,
                dstHeight = 3120.0,
            ),
        )
        assertFalse(
            WallpaperResizeCachePolicy.isAspectRatioDistorted(
                srcWidth = 1080.0,
                srcHeight = 2340.0,
                dstWidth = 1440.0,
                dstHeight = 3120.0,
            ),
        )
    }

    @Test
    fun aspectMatchingCandidateNeverReturnsWrongOrientationCache() {
        val portrait = "portrait" to (1440 to 3120)
        val landscape = "landscape" to (3120 to 1440)

        // 横向きキャンバスには横向きキャッシュのみを返し、無ければ null を返す。
        assertEquals(
            "landscape",
            WallpaperResizeCachePolicy.selectAspectMatchingCandidate(
                targetWidth = 3120,
                targetHeight = 1440,
                portrait = portrait,
                landscape = landscape,
                square = null,
            ),
        )
        assertNull(
            WallpaperResizeCachePolicy.selectAspectMatchingCandidate(
                targetWidth = 3120,
                targetHeight = 1440,
                portrait = portrait,
                landscape = null,
                square = null,
            ),
        )
    }

    @Test
    fun subRectCenterCropStaysInsideOriginalSrcRect() {
        val crop = WallpaperResizeCachePolicy.computeCenterCropSrcRect(
            srcLeft = 100,
            srcTop = 200,
            srcRight = 1100,
            srcBottom = 2200,
            dstWidth = 2000,
            dstHeight = 1000,
        )
        // src = 1000x2000, dstAspect = 2.0 -> cropHeight = 500, top = 200 + (2000 - 500)/2 = 950
        assertEquals(100, crop.left)
        assertEquals(1100, crop.right)
        assertEquals(950, crop.top)
        assertEquals(1450, crop.bottom)
    }

    @Test
    fun repeatedBlackFramesAfterResizeDoNotExtendDeadline() {
        val policy = WallpaperResizeCachePolicy(fallbackWindowMs = 2500L)
        policy.onRealBitmapDrawn(1080, 2400)
        for (time in listOf(1000L, 1200L, 3500L, 3501L, 6000L)) {
            policy.onFrameStarted(2400, 1080, time)
            assertEquals(time <= 3500L, policy.shouldUseFallback(2400, 1080, time, true))
        }
        policy.onRealBitmapDrawn(2400, 1080)
        assertTrue(policy.shouldUseFallback(2400, 1080, 6100L, true))
    }

    @Test fun stretchedImagesUsePreviousWallpaperOnlyDuringResizeGracePeriod() {
        val policy = WallpaperResizeCachePolicy(500)
        policy.onRealBitmapDrawn(100, 200)
        assertFalse(policy.mayReplaceStretchedDraw(100, 200, 1000))
        policy.onSurfaceChanged(200, 100, 1000)
        assertTrue(policy.mayReplaceStretchedDraw(200, 100, 1500))
        assertFalse(policy.mayReplaceStretchedDraw(100, 200, 1200))
        policy.onFrameStarted(200, 100, 1501)
        assertFalse(policy.mayReplaceStretchedDraw(200, 100, 1501))
        policy.onSurfaceChanged(100, 200, 2000)
        policy.onRealBitmapDrawn(100, 200)
        assertTrue(policy.shouldUseFallback(100, 200, 2010, isOpaqueBlackColor = true))
        assertFalse(policy.mayReplaceStretchedDraw(100, 200, 2010))
    }

    @Test fun distinctRegionsOfSameBitmapKeepTheirOffsetsForReplay() {
        val left = WallpaperBitmapKey(42, 3, 400, 300, WallpaperCropSourceRect(0, 50, 200, 250))
        val right = left.copy(source = WallpaperCropSourceRect(200, 50, 400, 250))
        assertEquals(2, setOf(left, right).size)
        assertEquals(WallpaperCropSourceRect(50, 50, 150, 250), left.cropFor(100, 200))
        assertEquals(WallpaperCropSourceRect(250, 50, 350, 250), right.cropFor(100, 200))
    }
}
