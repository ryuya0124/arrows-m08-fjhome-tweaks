package net.ryuya_dev.fjhometweaks.wallpaper

/** 保持中のコピーと別スレッドで作成中のコピーを合算する。呼び出し側のホルダーロックで保護する。 */
internal class WallpaperBudget {
    companion object {
        const val MAX_FRAMES = 8
        const val MAX_BYTES = 64L * 1024 * 1024

        fun copySize(width: Int, height: Int, bytesPerPixel: Int): Long? {
            if (width <= 0 || height <= 0 || bytesPerPixel <= 0) return null
            val pixels = width.toLong() * height
            if (pixels > MAX_BYTES / bytesPerPixel) return null
            return pixels * bytesPerPixel
        }
    }

    private var reserved = 0L

    fun reserve(cached: Long, bytes: Long): Boolean {
        if (bytes !in 1..MAX_BYTES || cached !in 0..(MAX_BYTES - reserved - bytes)) return false
        reserved += bytes
        return true
    }

    fun release(bytes: Long) {
        reserved -= bytes
    }

    fun fits(cached: Long, actual: Long): Boolean =
        actual in 1..MAX_BYTES && cached in 0..(MAX_BYTES - reserved - actual)
}
