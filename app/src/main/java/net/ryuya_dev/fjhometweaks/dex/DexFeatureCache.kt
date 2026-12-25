package net.ryuya_dev.fjhometweaks.dex

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.CrashGuard
import net.ryuya_dev.fjhometweaks.guard.writeAtomically
import org.luckypray.dexkit.DexKitBridge

/**
 * 機能別 DexKit 解析および永続キャッシュを管理するヘルパー。
 *
 * ホストプロセス（FjHome）の DE ストレージ専用ディレクトリへプロセス別キャッシュを
 * 原子書込で永続化し、2 回目以降の起動では DexKit を起動せず 1ms 未満でバインディングを復元する。
 * OS・SDK・FjHome APK・split APK・モジュールバージョンのいずれかが更新されると自動的に再解析される。
 */
object DexFeatureCache {
    private const val CACHE_SCHEMA_VERSION = 2
    private const val MAX_CACHE_ENTRIES = 24
    private const val STATE_READY = "ready"
    private const val STATE_MISSING = "missing"

    @Volatile private var moduleInfo: ApplicationInfo? = null
    @Volatile private var nativeLoaded = false
    private val memoryCache = ConcurrentHashMap<String, CachedEntry>()

    /** キャッシュされた解析結果。 */
    data class CachedEntry(
        val ready: Boolean,
        val bindings: Map<String, String>,
    )

    /** 解析対象 APK とストレージ情報。 */
    data class TargetInfo(
        val apkPath: String?,
        val deviceProtectedDataDir: String?,
        val processName: String?,
        val hostVersionCode: Long = 0L,
        val splitSourceDirs: List<String> = emptyList(),
    ) {
        val hostSignature by lazy {
            CrashGuard.hostSignatureForApk(apkPath, hostVersionCode, splitSourceDirs.toTypedArray())
        }
        internal val cacheFile by lazy { appCacheFile(this) }
        // 同一世代の即時登録と解析ワーカーで、初回読込時の内容を共有する。
        internal val properties by lazy { cacheFile?.let(::readProperties) }
    }

    /** モジュール APK 情報を登録し、ホストプロセス内から `libdexkit.so` を安全にロード可能にする。 */
    fun configureModule(info: ApplicationInfo?) {
        moduleInfo = info
    }

    /**
     * キャッシュからのみ高速にバインディングを読み取る（DexKit 解析は一切実行しない）。
     * メインスレッドをブロックせず起動時フック適用を行うために利用する。
     */
    fun readCachedFeature(featureId: String, target: TargetInfo): CachedEntry? =
        readCachedFeatures(listOf(featureId), target)[featureId]

    fun readCachedFeatures(featureIds: Collection<String>, target: TargetInfo): Map<String, CachedEntry> {
        if (featureIds.isEmpty()) return emptyMap()
        val apk = target.apkPath?.let(::File) ?: return emptyMap()
        if (!apk.isFile || !apk.canRead() || target.cacheFile == null) return emptyMap()
        return buildMap {
            for (id in featureIds) {
                val key = buildCacheKey(id, target)
                val cached = memoryCache[key] ?: decodeEntry(target.properties?.getProperty(key))
                    ?.also { memoryCache[key] = it }
                if (cached != null) put(id, cached)
            }
        }
    }

    /**
     * 複数機能のキャッシュミス分を 1 つの [DexKitBridge] でまとめて解析・永続化する
     * （バックグラウンドスレッドからの呼び出し専用）。
     * 一時例外が発生した機能には負キャッシュを書込まず次回再試行を許可する。
     */
    fun resolveFeaturesBatch(
        scanners: Map<String, (DexKitBridge) -> Map<String, String>?>,
        target: TargetInfo,
        canScan: () -> Boolean,
    ): Map<String, Map<String, String>> = resolveBatch(
        scanners, target, canScan,
        loadNative = ::ensureNativeLoaded,
        openBridge = { DexKitBridge.create(it) },
        configureBridge = { it.setThreadNum(2) },
    )

    /** 解析とキャッシュ確定の境界を、ネイティブライブラリなしでも検証できるようにする。 */
    @Synchronized
    internal fun <B : AutoCloseable> resolveBatch(
        scanners: Map<String, (B) -> Map<String, String>?>,
        target: TargetInfo,
        canScan: () -> Boolean,
        loadNative: () -> Unit,
        openBridge: (String) -> B,
        configureBridge: (B) -> Unit,
    ): Map<String, Map<String, String>> {
        val active = { canScan() && !Thread.currentThread().isInterrupted }
        val resolved = LinkedHashMap<String, Map<String, String>>()
        if (scanners.isEmpty()) return resolved

        val apk = target.apkPath?.let(::File)?.takeIf { it.isFile && it.canRead() }
        if (apk == null) {
            Log.w(TweaksConfig.LOG_TAG, "DEXKIT_APK_UNREADABLE path=${target.apkPath}")
            return resolved
        }

        val cacheFile = target.cacheFile ?: return resolved
        val cacheKeys = LinkedHashMap<String, String>()
        val missedFeatures = ArrayList<String>()

        val cachedFeatures = readCachedFeatures(scanners.keys, target)
        for (featureId in scanners.keys) {
            cacheKeys[featureId] = buildCacheKey(featureId, target)
            val cached = cachedFeatures[featureId]
            if (cached != null) {
                if (cached.ready) {
                    resolved[featureId] = cached.bindings
                }
            } else {
                missedFeatures += featureId
            }
        }

        if (missedFeatures.isEmpty() || !active()) return resolved

        runCatching { loadNative() }
            .onFailure { error ->
                Log.e(TweaksConfig.LOG_TAG, "DEXKIT_NATIVE_LOAD_FAILED", error)
                return resolved
            }

        val newDiskEntries = LinkedHashMap<String, CachedEntry>()
        runCatching {
                if (!active()) return resolved
                openBridge(apk.path).use { bridge ->
                    configureBridge(bridge)
                    for (featureId in missedFeatures) {
                        if (!active()) return resolved
                        val scanner = scanners[featureId] ?: continue
                        val key = cacheKeys[featureId] ?: continue
                        runCatching { scanner(bridge) }
                            .onSuccess { found ->
                                if (!found.isNullOrEmpty()) {
                                    val entry = CachedEntry(ready = true, bindings = found.toMap())
                                    newDiskEntries[key] = entry
                                    resolved[featureId] = entry.bindings
                                } else {
                                    // 正常完了して未検出だった場合のみ負キャッシュを保存
                                    val missing =
                                        CachedEntry(ready = false, bindings = emptyMap())
                                    newDiskEntries[key] = missing
                                }
                            }
                            .onFailure { scanError ->
                                // 一時例外時は負キャッシュを保存せず次回再試行を許可
                                Log.w(
                                    TweaksConfig.LOG_TAG,
                                    "DEXKIT_SCAN_ERROR feature=$featureId",
                                    scanError,
                                )
                            }
                    }
                }
            }
            .onFailure { bridgeError ->
                Log.e(TweaksConfig.LOG_TAG, "DEXKIT_BRIDGE_FAILED apk=${apk.path}", bridgeError)
                return resolved
            }

        // 最後の解析中に失効した世代の結果は、メモリにもディスクにも公開しない。
        if (newDiskEntries.isNotEmpty() && active()) {
            writeDiskEntries(cacheFile, newDiskEntries)
            memoryCache.putAll(newDiskEntries)
        }

        return resolved
    }

    /**
     * `libdexkit.so` を 3 段フォールバックでロードする。
     * 1. `nativeLibraryDir/libdexkit.so`
     * 2. `sourceDir!/lib/<abi>/libdexkit.so`（APK 内 STORED 非圧縮エントリ）
     * 3. `System.loadLibrary("dexkit")`
     */
    @Synchronized
    private fun ensureNativeLoaded() {
        if (nativeLoaded) return
        val info = moduleInfo
        loadNativeWithFallback(
            {
                val dir = checkNotNull(info?.nativeLibraryDir?.takeIf { it.isNotBlank() })
                val library = File(dir, "libdexkit.so")
                check(library.isFile)
                System.load(library.absolutePath)
            },
            {
                val source = checkNotNull(info?.sourceDir?.takeIf { it.isNotBlank() })
                val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
                val entry = checkNotNull(findStoredNativeEntry(File(source), abis))
                System.load("$source!/$entry")
            },
            { System.loadLibrary("dexkit") },
        )
        nativeLoaded = true
    }

    internal fun loadNativeWithFallback(vararg candidates: () -> Unit) {
        require(candidates.isNotEmpty())
        for ((index, load) in candidates.withIndex()) {
            try {
                load()
                return
            } catch (error: Throwable) {
                if (index == candidates.lastIndex) throw error
            }
        }
    }

    private fun findStoredNativeEntry(apk: File, abis: Array<String>): String? =
        runCatching {
                ZipFile(apk).use { zip ->
                    abis.map { "lib/$it/libdexkit.so" }.firstOrNull { entryName ->
                        zip.getEntry(entryName)?.method == ZipEntry.STORED
                    }
                }
            }
            .onFailure { error ->
                Log.w(TweaksConfig.LOG_TAG, "DEXKIT_ZIP_INSPECT_FAILED apk=${apk.path}", error)
            }
            .getOrNull()

    private fun appCacheFile(target: TargetInfo): File? {
        val baseFilesDir =
            CrashGuard.resolveDeviceProtectedFilesDir(
                deviceProtectedDataDir = target.deviceProtectedDataDir,
            ) ?: return null
        val dir = File(baseFilesDir, CrashGuard.GUARD_DIR_NAME)
        val sanitized = CrashGuard.sanitizeProcessName(target.processName)
        return File(dir, "dexkit_$sanitized.properties")
    }

    private fun buildCacheKey(featureId: String, target: TargetInfo): String =
        "$featureId|$CACHE_SCHEMA_VERSION|${BuildConfig.VERSION_CODE}|${target.hostSignature}"

    private fun encodeEntry(entry: CachedEntry): String = buildString {
        append(if (entry.ready) STATE_READY else STATE_MISSING)
        for ((k, v) in entry.bindings) {
            append('\n').append(k).append('=').append(v)
        }
    }

    private fun decodeEntry(raw: String?): CachedEntry? {
        if (raw.isNullOrEmpty()) return null
        val lines = raw.split('\n')
        val state = lines.firstOrNull()?.takeIf { it == STATE_READY || it == STATE_MISSING } ?: return null
        val bindings = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val sep = line.indexOf('=')
            if (sep <= 0) continue
            bindings[line.substring(0, sep)] = line.substring(sep + 1)
        }
        return CachedEntry(ready = state == STATE_READY, bindings = bindings)
    }

    private fun readProperties(cacheFile: File): Properties? {
        if (!cacheFile.isFile) return null
        return runCatching {
                val props = Properties()
                FileInputStream(cacheFile).use { props.load(it) }
                props
            }
            .onFailure { error ->
                Log.w(TweaksConfig.LOG_TAG, "DEXKIT_CACHE_READ_FAILED file=${cacheFile.path}", error)
            }
            .getOrNull()
    }

    internal fun writeDiskEntries(cacheFile: File, newEntries: Map<String, CachedEntry>) {
        val parent = cacheFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) return
        val lockFile = File(parent, "${cacheFile.name}.lock")
        runCatching {
                FileOutputStream(lockFile).use { lockStream ->
                    val lock = runCatching { lockStream.channel.lock() }.getOrNull()
                    try {
                        val props = Properties()
                        if (cacheFile.isFile) {
                            runCatching { FileInputStream(cacheFile).use { props.load(it) } }
                        }
                        if (props.size + newEntries.size > MAX_CACHE_ENTRIES) {
                            props.clear()
                        }
                        for ((k, v) in newEntries) {
                            props.setProperty(k, encodeEntry(v))
                        }
                        cacheFile.writeAtomically { props.store(it, "FjHomeTweaks DexKit Cache") }
                    } finally {
                        runCatching { lock?.release() }
                    }
                }
            }
            .onFailure { error ->
                Log.w(TweaksConfig.LOG_TAG, "DEXKIT_CACHE_WRITE_FAILED file=${cacheFile.path}", error)
            }
    }
}
