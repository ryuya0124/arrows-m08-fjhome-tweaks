package net.ryuya_dev.fjhometweaks.wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperBudgetTest {
    @Test fun copyRejectsOversizeAndOverflow() {
        assertNull(WallpaperBudget.copySize(Int.MAX_VALUE, Int.MAX_VALUE, 4))
        assertNull(WallpaperBudget.copySize(4097, 4096, 4))
        assertEquals(WallpaperBudget.MAX_BYTES, WallpaperBudget.copySize(4096, 4096, 4))
    }

    @Test fun concurrentCopiesAndCachedBytesShareOneBudget() {
        val budget = WallpaperBudget()
        val half = WallpaperBudget.MAX_BYTES / 2
        assertTrue(budget.reserve(half, half))
        assertFalse(budget.reserve(half, 1))
        assertFalse(budget.fits(half, 1))
        budget.release(half)
        assertFalse(budget.fits(half, half + 1))
        assertTrue(budget.fits(half, half))
        assertTrue(budget.reserve(half, half))
    }
}
