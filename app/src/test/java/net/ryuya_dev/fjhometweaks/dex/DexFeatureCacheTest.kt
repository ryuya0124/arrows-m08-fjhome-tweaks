package net.ryuya_dev.fjhometweaks.dex

import java.io.File
import java.io.IOException
import java.util.Properties
import net.ryuya_dev.fjhometweaks.guard.writeAtomically
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DexFeatureCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun extractedLibraryFailureFallsBackToApkAndStops() {
        val calls = mutableListOf<Int>()
        DexFeatureCache.loadNativeWithFallback(
            { calls += 1; throw UnsatisfiedLinkError() },
            { calls += 2 },
            { error("不要なライブラリ検索") },
        )
        assertEquals(listOf(1, 2), calls)
    }

    @Test fun bothExplicitLoadsFailThenLibrarySearchSucceeds() {
        val calls = mutableListOf<Int>()
        DexFeatureCache.loadNativeWithFallback(
            { calls += 1; throw SecurityException() },
            { calls += 2; throw UnsatisfiedLinkError() },
            { calls += 3 },
        )
        assertEquals(listOf(1, 2, 3), calls)
    }

    @Test fun totalFailureRethrowsLastError() {
        val last = UnsatisfiedLinkError("最終候補")
        val thrown = assertThrows(UnsatisfiedLinkError::class.java) {
            DexFeatureCache.loadNativeWithFallback(
                { throw UnsatisfiedLinkError() },
                { throw SecurityException() },
                { throw last },
            )
        }
        assertSame(last, thrown)
    }

    @Test fun cacheWriteAndRenameFailureLeaveNoTemporaryFiles() {
        val entries = mapOf("feature" to DexFeatureCache.CachedEntry(true, mapOf("key" to "method")))
        val file = File(folder.root, "cache.properties")
        DexFeatureCache.writeDiskEntries(file, entries)
        val props = Properties()
        file.inputStream().use { props.load(it) }
        assertEquals("ready\nkey=method", props.getProperty("feature"))
        val directory = folder.newFolder("occupied")
        DexFeatureCache.writeDiskEntries(directory, entries)
        assertFalse(folder.root.listFiles()!!.any { it.extension == "tmp" })
    }

    @Test fun partialWritePreservesOldFileAndCleansTemporaryFile() {
        val file = folder.newFile("cache.properties")
        file.writeText("previous")
        assertThrows(IOException::class.java) {
            file.writeAtomically {
                it.write(42)
                throw IOException("書込中断")
            }
        }
        assertEquals("previous", file.readText())
        assertEquals(listOf(file), folder.root.listFiles()!!.toList())
    }
}
