package net.ryuya_dev.fjhometweaks.hook

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import dev.ryuya.xposedkit.HookTransaction
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.wallpaper.WallpaperBitmapKey
import net.ryuya_dev.fjhometweaks.wallpaper.WallpaperBudget
import net.ryuya_dev.fjhometweaks.wallpaper.WallpaperCropSourceRect
import net.ryuya_dev.fjhometweaks.wallpaper.WallpaperResizeCachePolicy
import net.ryuya_dev.fjhometweaks.wallpaper.WallpaperSurfaceOrientation
import org.luckypray.dexkit.DexKitBridge

/** 壁紙エンジンがロック中のキャンバスだけを観測し、回転直後の黒画面と引き伸ばしを補正する。 */
internal class MultiplePictureWallpaperFeatureHook : FjHomeFeatureHook {
    override val featureId = TweaksConfig.KEY_MPW_RESIZE_FIX

    override fun scanDexBindings(bridge: DexKitBridge): Map<String, String>? = null

    private lateinit var context: HookContext
    private val holders = WeakHashMap<SurfaceHolder, HolderState>()
    private val budget = WallpaperBudget()
    private val frames = ConcurrentHashMap<Canvas, ActiveFrame>()
    private val fallbackPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    @Volatile private var retired = false
    @Volatile private var observing = false
    @Volatile private var lastFallbackLogMs = 0L
    @Volatile private var lastStretchFixLogMs = 0L

    private companion object {
        const val FALLBACK_LOG_INTERVAL_MS = 1_000L
    }

    private data class CachedWallpaper(val bitmap: Bitmap, val key: WallpaperBitmapKey)

    private inner class HolderState {
        val policy = WallpaperResizeCachePolicy()
        var portrait: CachedWallpaper? = null
        var landscape: CachedWallpaper? = null
        var square: CachedWallpaper? = null
        var latestOrientation: WallpaperSurfaceOrientation? = null

        var cacheRevision = 0L

        fun bytes(): Long {
            fun size(entry: CachedWallpaper?): Long {
                val bitmap = entry?.bitmap ?: return 0L
                return if (!bitmap.isRecycled) bitmap.allocationByteCount.toLong() else 0L
            }
            return size(portrait) + size(landscape) + size(square)
        }

        fun dropCopies() {
            portrait = null
            landscape = null
            square = null
            latestOrientation = null
        }

        fun prepareCopy(
            orientation: WallpaperSurfaceOrientation,
            canvasWidth: Int,
            canvasHeight: Int,
            source: Bitmap,
            region: WallpaperCropSourceRect,
        ): WallpaperBitmapKey? {
            if (source.isRecycled || source.width <= 1 || source.height <= 1) return null
            // キャンバスとアスペクト比が大きく乖離した古い向きのビットマップでキャッシュを汚染しない。
            if (
                WallpaperResizeCachePolicy.isAspectRatioDistorted(
                    srcWidth = region.width.toDouble(),
                    srcHeight = region.height.toDouble(),
                    dstWidth = canvasWidth.toDouble(),
                    dstHeight = canvasHeight.toDouble(),
                )
            ) {
                return null
            }
            val newKey =
                WallpaperBitmapKey(
                    identityHash = System.identityHashCode(source),
                    generationId = source.generationId,
                    width = source.width,
                    height = source.height,
                    source = region,
                )
            val existing =
                when (orientation) {
                    WallpaperSurfaceOrientation.PORTRAIT -> portrait
                    WallpaperSurfaceOrientation.LANDSCAPE -> landscape
                    WallpaperSurfaceOrientation.SQUARE -> square
                }
            if (existing != null && existing.key == newKey && !existing.bitmap.isRecycled) {
                latestOrientation = orientation
                return null
            }
            return newKey
        }

        fun storeCopy(orientation: WallpaperSurfaceOrientation, entry: CachedWallpaper) {
            when (orientation) {
                WallpaperSurfaceOrientation.PORTRAIT -> portrait = entry
                WallpaperSurfaceOrientation.LANDSCAPE -> landscape = entry
                WallpaperSurfaceOrientation.SQUARE -> square = entry
            }
            latestOrientation = orientation
        }

        private fun validPair(entry: CachedWallpaper?): Pair<CachedWallpaper, Pair<Int, Int>>? {
            val bmp = entry?.bitmap ?: return null
            if (bmp.isRecycled || bmp.width <= 1 || bmp.height <= 1) return null
            return entry to (entry.key.source.width to entry.key.source.height)
        }

        fun selectAspectMatchingBitmap(targetWidth: Int, targetHeight: Int): CachedWallpaper? {
            return WallpaperResizeCachePolicy.selectAspectMatchingCandidate(
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                portrait = validPair(portrait),
                landscape = validPair(landscape),
                square = validPair(square),
            )
        }

        fun selectFallbackBitmap(targetWidth: Int, targetHeight: Int): CachedWallpaper? {
            return WallpaperResizeCachePolicy.selectFallbackCandidate(
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                portrait = validPair(portrait),
                landscape = validPair(landscape),
                square = validPair(square),
                latestOrientation = latestOrientation,
            )
        }
    }

    private class ActiveFrame(
        val holder: SurfaceHolder,
        val state: HolderState,
        val canvas: Canvas,
        val width: Int,
        val height: Int,
        val nowMs: Long,
    ) {
        var drewBitmap: Boolean = false
        var drewColor: Boolean = false
        var drewOpaqueBlack: Boolean = false
        var correctedDistortion: Boolean = false
        var capturedRegion: WallpaperCropSourceRect? = null
        var capturedSource: WeakReference<Bitmap>? = null
    }

    fun clearAllState() {
        retired = true
        clearCaches()
    }

    fun clearCaches() =
        synchronized(holders) {
            observing = false
            frames.clear()
            // 旧世代の描画が完了するまではビットマップを直接解放しない。
            holders.clear()
        }

    private fun enabled(): Boolean {
        if (retired || context.health.suppressWork) return false
        if (
            context.isEnabled(TweaksConfig.KEY_MPW_RESIZE_FIX, TweaksConfig.DEFAULT_MPW_RESIZE_FIX)
        ) {
            return true
        }
        if (observing) clearCaches()
        return false
    }

    private fun stateFor(holder: SurfaceHolder): HolderState? =
        synchronized(holders) {
            if (!enabled()) return null
            observing = true
            holders.getOrPut(holder) { HolderState() }
        }

    override fun install(context: HookContext, dexBindings: Map<String, String>): Boolean {
        this.context = context
        context.installHooks { tx ->
            tx.addCleanup { clearCaches() }
            if (!registerHooks(tx)) return false
        }
        return true
    }

    private fun registerHooks(tx: HookTransaction): Boolean {
        val engine = WallpaperService.Engine::class.java
        val holder =
            Class.forName("com.android.internal.view.BaseSurfaceHolder", false, engine.classLoader)
        val surface = SurfaceHolder::class.java
        val integer = Int::class.javaPrimitiveType!!
        fun lifecycle(
            name: String,
            vararg types: Class<*>,
            action: (SurfaceHolder, Chain) -> Unit,
        ) {
            context.intercept(tx, engine.getDeclaredMethod(name, surface, *types)) { chain ->
                val target = chain.args.firstOrNull() as? SurfaceHolder
                // 作成・変更時の有効判定は stateFor で行い、破棄時は常に参照を外す。
                if (target != null) observe { action(target, chain) }
                chain.proceed()
            }
        }
        lifecycle("onSurfaceCreated") { target, _ -> stateFor(target) }
        lifecycle("onSurfaceChanged", integer, integer, integer) { target, chain ->
            val width = chain.args.getOrNull(2) as? Int ?: return@lifecycle
            val height = chain.args.getOrNull(3) as? Int ?: return@lifecycle
            val state = stateFor(target) ?: return@lifecycle
            synchronized(state) {
                state.policy.onSurfaceChanged(width, height, SystemClock.uptimeMillis())
            }
        }
        lifecycle("onSurfaceDestroyed") { target, _ ->
            synchronized(holders) {
                holders.remove(target)
                frames.entries.removeIf { it.value.holder === target }
            }
        }

        context.intercept(
            tx,
            holder.getDeclaredMethod("unlockCanvasAndPost", Canvas::class.java),
            onBypass = { chain ->
                val canvas = chain.args.firstOrNull() as? Canvas
                if (canvas != null) frames.remove(canvas)
            },
        ) { chain ->
            val canvas = chain.args.firstOrNull() as? Canvas
            if (canvas != null) {
                // 補完描画そのものを再び観測しないよう、先に登録を外す。
                val frame = frames.remove(canvas)
                if (enabled() && frame != null && frame.holder === chain.thisObject)
                    observe { finishObservedFrame(frame) }
            }
            chain.proceed()
        }
        var lockCount = 0
        fun lock(name: String, vararg types: Class<*>) {
            runCatching {
                context.intercept(tx, holder.getDeclaredMethod(name, *types)) { chain ->
                    val canvas = chain.proceed()
                    val target = chain.thisObject as? SurfaceHolder
                    if (canvas is Canvas && target != null && enabled())
                        observe { beginFrame(target, canvas) }
                    canvas
                }
                lockCount++
            }.onFailure { context.logWarn("壁紙の $name を登録できませんでした", it) }
        }
        lock("lockCanvas")
        lock("lockCanvas", Rect::class.java)
        lock("lockHardwareCanvas")
        if (lockCount == 0) return false
        hookCanvas(tx, Canvas::class.java)
        runCatching {
            context.installHooks(tx) { optional ->
                val recording = Class.forName("android.graphics.BaseRecordingCanvas", false, Canvas::class.java.classLoader)
                hookCanvas(optional, recording)
            }
        }.onFailure { context.logWarn("ハードウェア描画の壁紙補正を登録できませんでした", it) }
        context.logInfo("MPW_RESIZE_FIX_READY")
        return true
    }

    private inline fun observe(action: () -> Unit) {
        runCatching(action).onFailure { context.logWarn("壁紙フレームの観測に失敗しました", it) }
    }

    private fun beginFrame(holder: SurfaceHolder, canvas: Canvas) {
        // 再ロードや設定変更の直後は、すでに作成済みのエンジンも拾う。
        val state =
            synchronized(holders) { holders[holder] }
                ?: run {
                    if (
                        !holder.javaClass.name.startsWith(
                            "android.service.wallpaper.WallpaperService\$Engine"
                        )
                    )
                        return
                    stateFor(holder) ?: return
                }
        val frame =
            ActiveFrame(
                holder,
                state,
                canvas,
                canvas.width,
                canvas.height,
                SystemClock.uptimeMillis(),
            )
        synchronized(state) { state.policy.onFrameStarted(frame.width, frame.height, frame.nowMs) }
        synchronized(holders) {
            if (retired || context.health.suppressWork || holders[holder] !== state) return
            // 未解錠のキャンバスが残り続けても、次の描画を永久に拒否しない。
            if (frames.size >= WallpaperBudget.MAX_FRAMES && !frames.containsKey(canvas)) {
                frames.values.minByOrNull { it.nowMs }?.let { frames.remove(it.canvas, it) }
            }
            frames[canvas] = frame
        }
    }

    private fun hookCanvas(tx: HookTransaction, owner: Class<*>) {
        val integer = Int::class.javaPrimitiveType!!
        val scalar = Float::class.javaPrimitiveType!!
        val bitmap = Bitmap::class.java
        val paint = Paint::class.java
        val rect = Rect::class.java
        fun hook(name: String, vararg types: Class<*>) {
            // 継承したメソッドへの二重登録を避ける。
            val method = runCatching { owner.getDeclaredMethod(name, *types) }.getOrNull() ?: return
            context.intercept(tx, method) { chain ->
                if (!observing) return@intercept chain.proceed()
                val canvas = chain.thisObject as? Canvas ?: return@intercept chain.proceed()
                val frame = frames[canvas] ?: return@intercept chain.proceed()
                if (!enabled()) return@intercept chain.proceed()
                var replacement: Array<Any?>? = null
                observe {
                    val args = chain.args
                    if (name == "drawBitmap") {
                        replacement = observeBitmap(frame, args)
                    } else {
                        val color =
                            when (name) {
                                "drawARGB" ->
                                    Color.argb(
                                        args[0] as Int,
                                        args[1] as Int,
                                        args[2] as Int,
                                        args[3] as Int,
                                    )
                                "drawRGB" ->
                                    Color.rgb(args[0] as Int, args[1] as Int, args[2] as Int)
                                else -> args[0] as Int
                            }
                        val mode = args.getOrNull(1)
                        frame.drewColor = true
                        frame.drewOpaqueBlack =
                            mode == PorterDuff.Mode.CLEAR ||
                                mode == BlendMode.CLEAR ||
                                WallpaperResizeCachePolicy.isOpaqueBlackColor(color)
                    }
                }
                val changed = replacement
                if (changed == null) chain.proceed() else chain.proceed(changed)
            }
        }
        hook("drawBitmap", bitmap, scalar, scalar, paint)
        hook("drawBitmap", bitmap, rect, rect, paint)
        hook("drawBitmap", bitmap, rect, RectF::class.java, paint)
        hook("drawBitmap", bitmap, Matrix::class.java, paint)
        hook("drawColor", integer)
        hook("drawColor", integer, PorterDuff.Mode::class.java)
        hook("drawColor", integer, BlendMode::class.java)
        hook("drawARGB", integer, integer, integer, integer)
        hook("drawRGB", integer, integer, integer)
    }

    private fun observeBitmap(frame: ActiveFrame, args: List<Any?>): Array<Any?>? {
        val bitmap = args.firstOrNull() as? Bitmap ?: return null
        if (bitmap.isRecycled || bitmap.width <= 1 || bitmap.height <= 1) return null
        val alpha = (args.last() as? Paint)?.alpha ?: 255
        fun bounds() = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        val destination =
            when (args.size) {
                3 -> {
                    val matrix = args[1] as? Matrix ?: return null
                    bounds().also { matrix.mapRect(it) }
                }
                4 -> when (val target = args[2]) {
                    is Rect -> RectF(target)
                    is RectF -> target
                    else -> {
                        val x = args[1] as? Float ?: return null
                        val y = target as? Float ?: return null
                        if (!x.isFinite() || !y.isFinite()) return null
                        bounds().apply { offset(x, y) }
                    }
                }
                else -> return null
            }
        if (args.size == 4 && (args[2] is Rect || args[2] is RectF)) {
            interceptStretchedDraw(
                    frame,
                    args,
                    bitmap,
                    destination.left,
                    destination.top,
                    destination.right,
                    destination.bottom,
                )
                ?.let {
                    return it
                }
        }
        recordBitmapDraw(
            frame,
            bitmap,
            destination.left,
            destination.top,
            destination.right,
            destination.bottom,
            alpha,
            args[1] as? Rect,
        )
        return null
    }

    /**
     * 回転直後にアプリ本体が古い向きのビットマップを新向きのキャンバス全面へアスペクト比無視で 引き伸ばし描画しようとした場合、正常向きのキャッシュ壁紙または CenterCrop
     * 元矩形へ差し替える。
     *
     * アプリ側が再利用している `src` の `Rect` インスタンス自体は絶対に破壊せず、常に新しい `Rect` を渡す。
     */
    private fun interceptStretchedDraw(
        frame: ActiveFrame,
        args: List<Any?>,
        bitmap: Bitmap,
        dstLeft: Float,
        dstTop: Float,
        dstRight: Float,
        dstBottom: Float,
    ): Array<Any?>? {
        if (
            !WallpaperResizeCachePolicy.isFullScreenDestination(
                canvasWidth = frame.width,
                canvasHeight = frame.height,
                dstLeft = dstLeft,
                dstTop = dstTop,
                dstRight = dstRight,
                dstBottom = dstBottom,
            )
        ) {
            return null
        }
        val dstWidth = (dstRight - dstLeft).toDouble()
        val dstHeight = (dstBottom - dstTop).toDouble()
        val rawSrc = args[1] as? Rect
        val srcLeft = rawSrc?.left?.coerceIn(0, bitmap.width) ?: 0
        val srcTop = rawSrc?.top?.coerceIn(0, bitmap.height) ?: 0
        val srcRight = rawSrc?.right?.coerceIn(srcLeft, bitmap.width) ?: bitmap.width
        val srcBottom = rawSrc?.bottom?.coerceIn(srcTop, bitmap.height) ?: bitmap.height
        val srcWidth = srcRight - srcLeft
        val srcHeight = srcBottom - srcTop
        if (
            !WallpaperResizeCachePolicy.isAspectRatioDistorted(
                srcWidth = srcWidth.toDouble(),
                srcHeight = srcHeight.toDouble(),
                dstWidth = dstWidth,
                dstHeight = dstHeight,
            )
        ) {
            return null
        }

        val dstWidthInt = dstWidth.roundToInt().coerceAtLeast(1)
        val dstHeightInt = dstHeight.roundToInt().coerceAtLeast(1)
        val inGracePeriod: Boolean
        val cleanCached = synchronized(frame.state) {
            inGracePeriod = frame.state.policy.mayReplaceStretchedDraw(frame.width, frame.height, frame.nowMs)
            if (inGracePeriod) frame.state.selectAspectMatchingBitmap(dstWidthInt, dstHeightInt) else null
        }
        val replacement = args.toTypedArray()
        val crop = if (cleanCached != null) {
            replacement[0] = cleanCached.bitmap
            cleanCached.key.cropFor(dstWidthInt, dstHeightInt)
        } else {
            WallpaperResizeCachePolicy.computeCenterCropSrcRect(
                srcLeft, srcTop, srcRight, srcBottom, dstWidthInt, dstHeightInt,
            )
        }
        val region = Rect(crop.left, crop.top, crop.right, crop.bottom)
        replacement[1] = region
        val mode = if (cleanCached != null) "cache" else "crop"
        if (inGracePeriod) {
            frame.drewBitmap = true
            frame.correctedDistortion = true
        } else {
            // 通常の画像変更では新しい画像と実際に表示した切り出しを保存する。
            recordBitmapDraw(frame, bitmap, dstLeft, dstTop, dstRight, dstBottom,
                (args.last() as? Paint)?.alpha ?: 255, region)
        }
        if (frame.nowMs - lastStretchFixLogMs >= FALLBACK_LOG_INTERVAL_MS) {
            lastStretchFixLogMs = frame.nowMs
            context.logInfo(
                "MPW_STRETCH_FIX src=${srcWidth}x${srcHeight} dst=${dstWidthInt}x${dstHeightInt} mode=$mode"
            )
        }
        return replacement
    }

    private fun recordBitmapDraw(
        frame: ActiveFrame,
        bitmap: Bitmap,
        dstLeft: Float,
        dstTop: Float,
        dstRight: Float,
        dstBottom: Float,
        paintAlpha: Int,
        source: Rect?,
    ) {
        frame.drewBitmap = true
        if (
            WallpaperResizeCachePolicy.isFullScreenWallpaperCandidate(
                canvasWidth = frame.width,
                canvasHeight = frame.height,
                dstLeft = dstLeft,
                dstTop = dstTop,
                dstRight = dstRight,
                dstBottom = dstBottom,
                paintAlpha = paintAlpha,
            )
        ) {
            val region = if (source == null) WallpaperCropSourceRect(0, 0, bitmap.width, bitmap.height)
                else WallpaperCropSourceRect(source.left, source.top, source.right, source.bottom)
            if (region.left < 0 || region.top < 0 || region.right > bitmap.width ||
                region.bottom > bitmap.height || region.width <= 1 || region.height <= 1) return
            frame.capturedSource = WeakReference(bitmap)
            frame.capturedRegion = region
        }
    }

    private fun finishObservedFrame(frame: ActiveFrame) {
        val state = frame.state
        if (frame.drewBitmap) {
            // 歪みを応急補正したフレームでは再デコード完了扱いにせず、キャッシュも更新しない。
            if (frame.correctedDistortion) return
            val captured: Bitmap
            val orientation = WallpaperResizeCachePolicy.classifyOrientation(frame.width, frame.height)
            val revision: Long
            val key = synchronized(state) {
                state.policy.onRealBitmapDrawn(frame.width, frame.height)
                revision = ++state.cacheRevision
                if (retired) return
                captured = frame.capturedSource?.get() ?: return
                val region = frame.capturedRegion ?: return
                state.prepareCopy(orientation, frame.width, frame.height, captured, region) ?: return
            }
            val config = if (captured.config == Bitmap.Config.RGB_565) Bitmap.Config.RGB_565
                else Bitmap.Config.ARGB_8888
            val size = WallpaperBudget.copySize(captured.width, captured.height,
                if (config == Bitmap.Config.RGB_565) 2 else 4) ?: return
            fun cachedBytes() = holders.values.sumOf { it.bytes() }
            fun valid() = !retired && !context.health.suppressWork && holders[frame.holder] === state
            synchronized(holders) {
                if (!valid()) return
                if (!budget.reserve(cachedBytes(), size)) {
                    synchronized(state) { state.dropCopies() }
                    if (!budget.reserve(cachedBytes(), size)) return
                }
            }

            // 作成中はロックを離し、破棄済みのホルダーや旧世代へは書き戻さない。
            var copied: Bitmap? = null
            try {
                if (!context.health.suppressWork && !captured.isRecycled) copied = captured.copy(config, false)
            } catch (_: OutOfMemoryError) {
                clearCaches()
            } finally {
                synchronized(holders) {
                    budget.release(size)
                    val bitmap = copied
                    if (bitmap != null && valid() && budget.fits(cachedBytes(), bitmap.allocationByteCount.toLong())) {
                        synchronized(state) {
                            if (state.cacheRevision == revision) {
                                state.storeCopy(orientation, CachedWallpaper(bitmap, key))
                                copied = null
                            }
                        }
                    }
                }
                // 公開していないコピーだけは描画中の参照が無いため直ちに解放できる。
                copied?.recycle()
            }
            return
        }
        if (!frame.drewColor) return

        val fallback =
            synchronized(state) {
                if (
                    !state.policy.shouldUseFallback(
                        canvasWidth = frame.width,
                        canvasHeight = frame.height,
                        nowMs = frame.nowMs,
                        isOpaqueBlackColor = frame.drewOpaqueBlack,
                    )
                ) {
                    return@synchronized null
                }
                state.selectFallbackBitmap(frame.width, frame.height)
            } ?: return

        val fallbackBitmap = fallback.bitmap
        if (fallbackBitmap.isRecycled || context.health.suppressWork) return
        val crop = fallback.key.cropFor(frame.width, frame.height)
        val srcRect = Rect(crop.left, crop.top, crop.right, crop.bottom)
        val dstRect = Rect(0, 0, frame.width, frame.height)
        val saveCount = frame.canvas.save()
        try {
            frame.canvas.setMatrix(null)
            frame.canvas.drawBitmap(fallbackBitmap, srcRect, dstRect, fallbackPaint)
        } finally {
            frame.canvas.restoreToCount(saveCount)
        }
        if (frame.nowMs - lastFallbackLogMs >= FALLBACK_LOG_INTERVAL_MS) {
            lastFallbackLogMs = frame.nowMs
            context.logInfo(
                "MPW_RESIZE_FALLBACK surface=${frame.width}x${frame.height} " +
                    "cached=${fallbackBitmap.width}x${fallbackBitmap.height} black=${frame.drewOpaqueBlack}"
            )
        }
    }
}
