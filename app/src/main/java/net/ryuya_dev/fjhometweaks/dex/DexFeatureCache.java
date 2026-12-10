package net.ryuya_dev.fjhometweaks.dex;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.channels.FileLock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.ryuya_dev.fjhometweaks.BuildConfig;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;
import net.ryuya_dev.fjhometweaks.guard.CrashGuard;

/**
 * 機能別 DexKit 解析および永続キャッシュを管理するヘルパー。
 *
 * <p>ホストプロセス（FjHome）の DE ストレージ専用ディレクトリへプロセス別キャッシュを
 * 原子書込で永続化し、2 回目以降の起動では DexKit を起動せず 1ms 未満でバインディングを復元する。
 * OS・SDK・FjHome APK・split APK・モジュールバージョンのいずれかが更新されると自動的に再解析される。</p>
 */
public final class DexFeatureCache {

    private static final int CACHE_SCHEMA_VERSION = 1;
    private static final int MAX_CACHE_ENTRIES = 24;
    private static final String STATE_READY = "ready";
    private static final String STATE_MISSING = "missing";

    private static volatile ApplicationInfo moduleInfo;
    private static volatile boolean nativeLoaded;
    private static final ConcurrentHashMap<String, CachedEntry> MEMORY_CACHE =
            new ConcurrentHashMap<>();

    /** DexKit 解析を行う機能ごとのスキャナー。 */
    public interface FeatureScanner {
        /**
         * DexKitBridge を用いて対象バインディングを検索する。
         * 見つかった場合は空でない Map、正常解析して見つからなかった場合は null を返す。
         */
        Map<String, String> scan(DexKitBridge bridge) throws Throwable;
    }

    /** キャッシュされた解析結果。 */
    public static final class CachedEntry {
        public final boolean ready;
        public final Map<String, String> bindings;

        public CachedEntry(boolean ready, Map<String, String> bindings) {
            this.ready = ready;
            this.bindings = bindings != null
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(bindings))
                    : Collections.emptyMap();
        }
    }

    /** 解析対象 APK とストレージ情報。 */
    public static final class TargetInfo {
        public final String apkPath;
        public final String deviceProtectedDataDir;
        public final String dataDir;
        public final String processName;
        public final long hostVersionCode;
        public final String[] splitSourceDirs;

        public TargetInfo(
                String apkPath,
                String deviceProtectedDataDir,
                String dataDir,
                String processName,
                long hostVersionCode,
                String[] splitSourceDirs
        ) {
            this.apkPath = apkPath;
            this.deviceProtectedDataDir = deviceProtectedDataDir;
            this.dataDir = dataDir;
            this.processName = processName;
            this.hostVersionCode = hostVersionCode;
            this.splitSourceDirs = splitSourceDirs;
        }
    }

    private DexFeatureCache() {
    }

    /** モジュール APK 情報を登録し、ホストプロセス内から libdexkit.so を安全にロード可能にする。 */
    public static void configureModule(ApplicationInfo info) {
        moduleInfo = info;
    }

    /**
     * キャッシュからのみ高速にバインディングを読み取る（DexKit 解析は一切実行しない）。
     * メインスレッドをブロックせず起動時フック適用を行うために利用する。
     */
    public static CachedEntry readCachedFeature(String featureId, TargetInfo target) {
        if (target == null || target.apkPath == null || target.apkPath.isEmpty()) {
            return null;
        }
        File apk = new File(target.apkPath);
        if (!apk.isFile() || !apk.canRead()) {
            return null;
        }
        String key = buildCacheKey(featureId, apk, target);
        CachedEntry inMemory = MEMORY_CACHE.get(key);
        if (inMemory != null) {
            return inMemory;
        }
        File cacheFile = appCacheFile(target);
        if (cacheFile == null) {
            return null;
        }
        CachedEntry fromDisk = readDiskEntry(cacheFile, key);
        if (fromDisk != null) {
            MEMORY_CACHE.put(key, fromDisk);
        }
        return fromDisk;
    }

    /**
     * 複数機能のキャッシュミス分を 1 つの {@link DexKitBridge} でまとめて解析・永続化する
     * （バックグラウンドスレッドからの呼び出し専用）。
     * 一時例外が発生した機能には {@code STATE_MISSING} を書込まず次回再試行を許可する。
     */
    public static synchronized Map<String, Map<String, String>> resolveFeaturesBatch(
            Map<String, FeatureScanner> scanners,
            TargetInfo target
    ) {
        Map<String, Map<String, String>> resolved = new LinkedHashMap<>();
        if (scanners == null || scanners.isEmpty() || target == null || target.apkPath == null) {
            return resolved;
        }
        File apk = new File(target.apkPath);
        if (!apk.isFile() || !apk.canRead()) {
            Log.w(TweaksConfig.LOG_TAG, "DEXKIT_APK_UNREADABLE path=" + target.apkPath);
            return resolved;
        }

        File cacheFile = appCacheFile(target);
        Map<String, String> cacheKeys = new LinkedHashMap<>();
        List<String> missedFeatures = new ArrayList<>();

        for (String featureId : scanners.keySet()) {
            String key = buildCacheKey(featureId, apk, target);
            cacheKeys.put(featureId, key);

            CachedEntry cached = MEMORY_CACHE.get(key);
            if (cached == null && cacheFile != null) {
                cached = readDiskEntry(cacheFile, key);
                if (cached != null) {
                    MEMORY_CACHE.put(key, cached);
                }
            }

            if (cached != null) {
                if (cached.ready) {
                    resolved.put(featureId, cached.bindings);
                }
            } else {
                missedFeatures.add(featureId);
            }
        }

        if (missedFeatures.isEmpty()) {
            return resolved;
        }

        try {
            ensureNativeLoaded();
        } catch (Throwable error) {
            Log.e(TweaksConfig.LOG_TAG, "DEXKIT_NATIVE_LOAD_FAILED", error);
            return resolved;
        }

        Map<String, CachedEntry> newDiskEntries = new LinkedHashMap<>();
        try (DexKitBridge bridge = DexKitBridge.create(apk.getPath())) {
            bridge.setThreadNum(2);
            for (String featureId : missedFeatures) {
                FeatureScanner scanner = scanners.get(featureId);
                if (scanner == null) {
                    continue;
                }
                String key = cacheKeys.get(featureId);
                try {
                    Map<String, String> found = scanner.scan(bridge);
                    if (found != null && !found.isEmpty()) {
                        CachedEntry entry = new CachedEntry(true, found);
                        MEMORY_CACHE.put(key, entry);
                        newDiskEntries.put(key, entry);
                        resolved.put(featureId, entry.bindings);
                    } else {
                        // 正常完了して未検出だった場合のみ負キャッシュを保存
                        CachedEntry missing = new CachedEntry(false, Collections.emptyMap());
                        MEMORY_CACHE.put(key, missing);
                        newDiskEntries.put(key, missing);
                    }
                } catch (Throwable scanError) {
                    // 一時例外時は負キャッシュを保存せず次回再試行を許可
                    Log.w(
                            TweaksConfig.LOG_TAG,
                            "DEXKIT_SCAN_ERROR feature=" + featureId,
                            scanError
                    );
                }
            }
        } catch (Throwable bridgeError) {
            Log.e(TweaksConfig.LOG_TAG, "DEXKIT_BRIDGE_FAILED apk=" + apk.getPath(), bridgeError);
        }

        if (cacheFile != null && !newDiskEntries.isEmpty()) {
            writeDiskEntries(cacheFile, newDiskEntries);
        }

        return resolved;
    }

    /**
     * {@code libdexkit.so} を 3 段フォールバックでロードする。
     * 1. {@code nativeLibraryDir/libdexkit.so}
     * 2. {@code sourceDir!/lib/<abi>/libdexkit.so}（APK 内 STORED 非圧縮エントリ）
     * 3. {@code System.loadLibrary("dexkit")}
     */
    private static synchronized void ensureNativeLoaded() {
        if (nativeLoaded) {
            return;
        }
        ApplicationInfo info = moduleInfo;
        String[] abis = Process.is64Bit() ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;

        if (info != null && info.nativeLibraryDir != null && !info.nativeLibraryDir.isEmpty()) {
            File extracted = new File(info.nativeLibraryDir, "libdexkit.so");
            if (extracted.isFile()) {
                System.load(extracted.getAbsolutePath());
                nativeLoaded = true;
                return;
            }
        }

        if (info != null && info.sourceDir != null && !info.sourceDir.isEmpty()) {
            File apk = new File(info.sourceDir);
            if (apk.isFile()) {
                String storedEntry = findStoredNativeEntry(apk, abis);
                if (storedEntry != null) {
                    System.load(info.sourceDir + "!/" + storedEntry);
                    nativeLoaded = true;
                    return;
                }
            }
        }

        System.loadLibrary("dexkit");
        nativeLoaded = true;
    }

    private static String findStoredNativeEntry(File apk, String[] abis) {
        try (ZipFile zip = new ZipFile(apk)) {
            for (String abi : abis) {
                String entryName = "lib/" + abi + "/libdexkit.so";
                ZipEntry entry = zip.getEntry(entryName);
                if (entry != null && entry.getMethod() == ZipEntry.STORED) {
                    return entryName;
                }
            }
        } catch (Throwable error) {
            Log.w(TweaksConfig.LOG_TAG, "DEXKIT_ZIP_INSPECT_FAILED apk=" + apk.getPath(), error);
        }
        return null;
    }

    private static File appCacheFile(TargetInfo target) {
        File baseFilesDir = CrashGuard.resolveDeviceProtectedFilesDir(
                null,
                target.deviceProtectedDataDir,
                target.dataDir
        );
        if (baseFilesDir == null) {
            return null;
        }
        File dir = new File(baseFilesDir, CrashGuard.GUARD_DIR_NAME);
        String sanitized = CrashGuard.sanitizeProcessName(target.processName);
        return new File(dir, "dexkit_" + sanitized + ".properties");
    }

    private static String buildCacheKey(String featureId, File apk, TargetInfo target) {
        String fingerprint = Build.FINGERPRINT != null ? Build.FINGERPRINT : "";
        String splitSig = buildSplitSignature(target.splitSourceDirs);
        return featureId
                + "|" + CACHE_SCHEMA_VERSION
                + "|" + BuildConfig.VERSION_CODE
                + "|" + fingerprint
                + "|" + Build.VERSION.SDK_INT
                + "|" + target.hostVersionCode
                + "|" + apk.getPath()
                + "|" + apk.length()
                + "|" + apk.lastModified()
                + "|" + splitSig;
    }

    private static String buildSplitSignature(String[] splitSourceDirs) {
        if (splitSourceDirs == null || splitSourceDirs.length == 0) {
            return "";
        }
        List<String> sorted = new ArrayList<>();
        for (String path : splitSourceDirs) {
            if (path != null && !path.trim().isEmpty()) {
                sorted.add(path);
            }
        }
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String path = sorted.get(i);
            File file = new File(path);
            if (file.isFile()) {
                sb.append(path).append(':').append(file.length()).append(':').append(file.lastModified());
            } else {
                sb.append(path);
            }
        }
        return sb.toString();
    }

    private static String encodeEntry(CachedEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append(entry.ready ? STATE_READY : STATE_MISSING);
        for (Map.Entry<String, String> item : entry.bindings.entrySet()) {
            sb.append('\n').append(item.getKey()).append('=').append(item.getValue());
        }
        return sb.toString();
    }

    private static CachedEntry decodeEntry(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String[] lines = raw.split("\n");
        if (lines.length == 0) {
            return null;
        }
        String state = lines[0];
        if (!STATE_READY.equals(state) && !STATE_MISSING.equals(state)) {
            return null;
        }
        Map<String, String> bindings = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int sep = line.indexOf('=');
            if (sep <= 0) {
                continue;
            }
            bindings.put(line.substring(0, sep), line.substring(sep + 1));
        }
        return new CachedEntry(STATE_READY.equals(state), bindings);
    }

    private static CachedEntry readDiskEntry(File cacheFile, String key) {
        if (!cacheFile.isFile()) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(cacheFile)) {
            Properties props = new Properties();
            props.load(fis);
            return decodeEntry(props.getProperty(key));
        } catch (Throwable error) {
            Log.w(TweaksConfig.LOG_TAG, "DEXKIT_CACHE_READ_FAILED file=" + cacheFile.getPath(), error);
            return null;
        }
    }

    private static void writeDiskEntries(File cacheFile, Map<String, CachedEntry> newEntries) {
        File parent = cacheFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            return;
        }
        File lockFile = new File(parent, cacheFile.getName() + ".lock");
        try (FileOutputStream lockStream = new FileOutputStream(lockFile)) {
            FileLock lock = null;
            try {
                lock = lockStream.getChannel().lock();
                Properties props = new Properties();
                if (cacheFile.isFile()) {
                    try (FileInputStream fis = new FileInputStream(cacheFile)) {
                        props.load(fis);
                    } catch (Throwable ignored) {
                    }
                }
                if (props.size() + newEntries.size() > MAX_CACHE_ENTRIES) {
                    props.clear();
                }
                for (Map.Entry<String, CachedEntry> item : newEntries.entrySet()) {
                    props.setProperty(item.getKey(), encodeEntry(item.getValue()));
                }
                File tempFile = new File(parent, cacheFile.getName() + "." + System.nanoTime() + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                    props.store(fos, "FjHomeTweaks DexKit Cache");
                    fos.flush();
                    fos.getFD().sync();
                }
                if (!tempFile.renameTo(cacheFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    tempFile.delete();
                }
            } finally {
                if (lock != null) {
                    try {
                        lock.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TweaksConfig.LOG_TAG, "DEXKIT_CACHE_WRITE_FAILED file=" + cacheFile.getPath(), error);
        }
    }
}
