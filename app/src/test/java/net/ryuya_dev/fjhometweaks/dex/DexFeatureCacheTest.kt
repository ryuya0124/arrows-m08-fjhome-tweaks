package net.ryuya_dev.fjhometweaks.dex

import java.io.File
import java.io.IOException
import java.util.Properties
import net.ryuya_dev.fjhometweaks.guard.CrashGuard
import net.ryuya_dev.fjhometweaks.guard.writeAtomically
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    @Test fun invalidationDuringFinalScanLeavesDiskAndMemoryUntouched() {
        verifyCancelledScan(interrupt = false)
    }

    @Test fun interruptionDuringFinalScanLeavesDiskAndMemoryUntouched() {
        verifyCancelledScan(interrupt = true)
    }

    private fun verifyCancelledScan(interrupt: Boolean) {
        val apk = folder.newFile("base.apk")
        val target = DexFeatureCache.TargetInfo(apk.path, folder.root.path, "host")
        val cache = File(folder.root, "files/${CrashGuard.GUARD_DIR_NAME}/dexkit_host.properties")
        cache.parentFile!!.mkdirs()
        cache.writeText("previous=ready")
        var active = true
        var closed = false
        val scanned = mutableListOf<String>()
        val scanners = linkedMapOf<String, (AutoCloseable) -> Map<String, String>?>(
            "first" to { _: AutoCloseable ->
                scanned += "first"
                mapOf("method" to "launch")
            },
            "last" to { _: AutoCloseable ->
                scanned += "last"
                if (interrupt) Thread.currentThread().interrupt() else active = false
                null
            },
        )
        try {
            DexFeatureCache.resolveBatch(
                scanners, target, canScan = { active },
                loadNative = {}, openBridge = { AutoCloseable { closed = true } }, configureBridge = {},
            )
        } finally {
            // テスト実行スレッドに割り込み状態を残さない。
            if (interrupt) Thread.interrupted()
        }
        assertTrue(closed)
        assertEquals(listOf("first", "last"), scanned)
        assertEquals("previous=ready", cache.readText())
        for (id in scanners.keys) assertNull(DexFeatureCache.readCachedFeature(id, target))

        // 次世代では同じ対象の解析をやり直せる。
        val retry = mapOf<String, (AutoCloseable) -> Map<String, String>?>(
            "first" to { _: AutoCloseable -> mapOf("method" to "retry") },
        )
        DexFeatureCache.resolveBatch(
            retry, target, canScan = { true },
            loadNative = {}, openBridge = { AutoCloseable {} }, configureBridge = {},
        )
        assertTrue(cache.readText().contains("retry"))
        assertEquals("retry", DexFeatureCache.readCachedFeature("first", target)?.bindings?.get("method"))
    }

    @Test fun noDeviceStorageSkipsCacheAndNativeScan() {
        val target = DexFeatureCache.TargetInfo(folder.newFile("host.apk").path, null, "host")
        val scanners = mapOf<String, (AutoCloseable) -> Map<String, String>?>(
            "feature" to { error("解析が開始されました") },
        )
        val result = DexFeatureCache.resolveBatch(scanners, target, canScan = { true },
            loadNative = { error("ライブラリが読み込まれました") },
            openBridge = { error("解析が開始されました") }, configureBridge = {})
        assertTrue(result.isEmpty())
        assertNull(target.cacheFile)
    }

    @Test fun oneGenerationUsesOneSignatureAndOnePropertiesSnapshot() {
        val apk = folder.newFile("host.apk")
        val target = DexFeatureCache.TargetInfo(apk.path, folder.root.path, "host")
        val signature = target.hostSignature
        val file = checkNotNull(target.cacheFile)
        file.parentFile!!.mkdirs()
        file.writeText("previous=ready")
        DexFeatureCache.readCachedFeatures(listOf("first", "second"), target)
        val properties = checkNotNull(target.properties)
        file.writeText("previous=changed")
        apk.writeText("changed")
        DexFeatureCache.readCachedFeatures(listOf("third"), target)
        assertSame(properties, target.properties)
        assertEquals("ready", properties.getProperty("previous"))
        assertEquals(signature, target.hostSignature)
        val next = target.copy()
        assertEquals("changed", next.properties?.getProperty("previous"))
        assertFalse(signature == next.hostSignature)
    }
}
