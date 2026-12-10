package net.ryuya_dev.fjhometweaks.guard;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.channels.FileLock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * 起動時の連続失敗を検知してフックを自動停止するバージョン認識型クラッシュガード。
 *
 * <p>モジュールバージョン・OS ビルド・対象 FjHome APK のいずれかが更新されるか、
 * 設定画面から手動リセット（{@code resetEpoch} 更新）が行われると自動的に解除される。
 * 状態ファイルは DE ストレージ専用ディレクトリへ FileLock + 一時ファイル + {@code fd.sync()} +
 * 原子リネームで永続化し、クラッシュ直前でも破損を防ぐ。</p>
 */
public final class CrashGuard {

    /** 状態ファイルおよび DexKit キャッシュを格納する DE ストレージ専用サブディレクトリ名 */
    public static final String GUARD_DIR_NAME = "fjhometweaks_guard";

    /** 連続失敗による自動セーフモード発動までの許容ストライク数 */
    public static final int MAX_STRIKES = 3;

    /** 保存されたクラッシュガード状態。 */
    public static final class State {
        public final int moduleVersion;
        public final String hostSignature;
        public final int strikes;
        public final boolean disabled;
        public final long resetEpoch;

        public State(
                int moduleVersion,
                String hostSignature,
                int strikes,
                boolean disabled,
                long resetEpoch
        ) {
            this.moduleVersion = moduleVersion;
            this.hostSignature = hostSignature != null ? hostSignature : "";
            this.strikes = strikes;
            this.disabled = disabled;
            this.resetEpoch = resetEpoch;
        }

        public static State empty() {
            return new State(0, "", 0, false, 0L);
        }
    }

    /** {@link #beginAttempt} の評価結果。 */
    public static final class BeginResult {
        public final boolean allowed;
        public final State state;

        public BeginResult(boolean allowed, State state) {
            this.allowed = allowed;
            this.state = state;
        }
    }

    private CrashGuard() {
    }

    /**
     * 起動試行時の状態遷移を評価する。
     * バージョン・ホスト署名・リセットエポックのいずれかが変化していれば状態を初期化する。
     */
    public static BeginResult evaluateBegin(
            State current,
            int moduleVersion,
            String hostSignature,
            long resetEpoch
    ) {
        String safeHost = hostSignature != null ? hostSignature : "";
        boolean versionChanged = current.moduleVersion != moduleVersion
                || !safeHost.equals(current.hostSignature);
        boolean epochReset = resetEpoch > 0L && current.resetEpoch != resetEpoch;

        State base = (versionChanged || epochReset)
                ? new State(moduleVersion, safeHost, 0, false, resetEpoch)
                : current;

        if (base.disabled || base.strikes >= MAX_STRIKES) {
            State blockedState = new State(
                    base.moduleVersion,
                    base.hostSignature,
                    base.strikes,
                    true,
                    base.resetEpoch
            );
            return new BeginResult(false, blockedState);
        }

        int nextStrikes = base.strikes + 1;
        long effectiveEpoch = resetEpoch > 0L ? resetEpoch : base.resetEpoch;
        State nextState = new State(
                moduleVersion,
                safeHost,
                nextStrikes,
                nextStrikes >= MAX_STRIKES,
                effectiveEpoch
        );
        return new BeginResult(true, nextState);
    }

    /** 安定稼働確認後の正常状態を生成する。 */
    public static State evaluateHealthy(
            int moduleVersion,
            String hostSignature,
            long resetEpoch
    ) {
        return new State(
                moduleVersion,
                hostSignature != null ? hostSignature : "",
                0,
                false,
                resetEpoch
        );
    }

    /** プロセス名をファイル名として安全な文字列へ正規化する。 */
    public static String sanitizeProcessName(String processName) {
        if (processName == null) {
            return "main";
        }
        String cleaned = processName.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (cleaned.length() > 96) {
            cleaned = cleaned.substring(0, 96);
        }
        return cleaned.isEmpty() ? "main" : cleaned;
    }

    /** DE ストレージの files ディレクトリを優先的に解決する（cache は使用しない）。 */
    public static File resolveDeviceProtectedFilesDir(
            Context context,
            String deviceProtectedDataDir,
            String dataDir
    ) {
        if (context != null) {
            try {
                File fromContext = context.createDeviceProtectedStorageContext().getFilesDir();
                if (fromContext != null) {
                    return fromContext;
                }
            } catch (Throwable ignored) {
            }
        }
        if (deviceProtectedDataDir != null && !deviceProtectedDataDir.trim().isEmpty()) {
            return new File(deviceProtectedDataDir, "files");
        }
        if (dataDir != null && !dataDir.trim().isEmpty()) {
            return new File(dataDir, "files");
        }
        return null;
    }

    /** アプリホスト用のクラッシュガード状態ファイルをプロセス別に生成する。 */
    public static File appFile(
            Context context,
            String deviceProtectedDataDir,
            String dataDir,
            String processName
    ) {
        File baseFilesDir = resolveDeviceProtectedFilesDir(context, deviceProtectedDataDir, dataDir);
        if (baseFilesDir == null) {
            return null;
        }
        File guardDir = new File(baseFilesDir, GUARD_DIR_NAME);
        String sanitizedProcess = sanitizeProcessName(processName);
        return new File(guardDir, "crash_guard_" + sanitizedProcess + ".properties");
    }

    /** 対象 APK・OS ビルド・SDK・split APK を網羅するホスト識別署名を生成する。 */
    public static String hostSignatureForApk(
            String apkPath,
            long hostVersionCode,
            String[] splitSourceDirs
    ) {
        String fingerprint = safeFingerprint();
        int sdkInt = safeSdkInt();
        String basePart = "";
        if (apkPath != null && !apkPath.isEmpty()) {
            File apkFile = new File(apkPath);
            if (apkFile.isFile()) {
                basePart = apkFile.getPath() + "|" + apkFile.length() + "|" + apkFile.lastModified();
            } else {
                basePart = apkPath;
            }
        }

        StringBuilder splitBuilder = new StringBuilder();
        if (splitSourceDirs != null && splitSourceDirs.length > 0) {
            List<String> sortedSplits = new ArrayList<>();
            for (String path : splitSourceDirs) {
                if (path != null && !path.trim().isEmpty()) {
                    sortedSplits.add(path);
                }
            }
            Collections.sort(sortedSplits);
            for (int i = 0; i < sortedSplits.size(); i++) {
                if (i > 0) {
                    splitBuilder.append(',');
                }
                String path = sortedSplits.get(i);
                File splitFile = new File(path);
                if (splitFile.isFile()) {
                    splitBuilder.append(path)
                            .append(':')
                            .append(splitFile.length())
                            .append(':')
                            .append(splitFile.lastModified());
                } else {
                    splitBuilder.append(path);
                }
            }
        }

        return fingerprint + "|" + sdkInt + "|" + hostVersionCode + "|" + basePart + "|" + splitBuilder;
    }

    /**
     * 起動試行を記録し、フック実行を許可するかどうかを返す。
     * ファイルロックによりマルチプロセス・マルチスレッド競合を防ぐ。
     */
    public static synchronized BeginResult beginAttempt(
            File file,
            String hostSignature,
            int moduleVersion,
            long resetEpoch
    ) {
        if (file == null) {
            return new BeginResult(true, evaluateHealthy(moduleVersion, hostSignature, resetEpoch));
        }
        return withFileLock(file, () -> {
            State current = readState(file);
            BeginResult result = evaluateBegin(current, moduleVersion, hostSignature, resetEpoch);
            if (!result.allowed) {
                logWarn(
                        "CRASH_GUARD_BLOCKED file=" + file.getName()
                                + " module=" + moduleVersion
                                + " strikes=" + current.strikes,
                        null
                );
                return result;
            }
            writeState(file, result.state);
            return result;
        });
    }

    /** 起動後の安定稼働を確認した段階でストライク数を 0 へリセットする。 */
    public static synchronized void markHealthy(
            File file,
            String hostSignature,
            int moduleVersion,
            long resetEpoch
    ) {
        if (file == null) {
            return;
        }
        withFileLock(file, () -> {
            long effectiveEpoch = resetEpoch > 0L ? resetEpoch : readState(file).resetEpoch;
            writeState(file, evaluateHealthy(moduleVersion, hostSignature, effectiveEpoch));
            return null;
        });
    }

    /** 保存されている状態ファイルを読み取る。 */
    public static State readState(File file) {
        if (file == null || !file.isFile()) {
            return State.empty();
        }
        try (FileInputStream fis = new FileInputStream(file)) {
            Properties props = new Properties();
            props.load(fis);
            int moduleVersion = parseInt(props.getProperty("moduleVersion"), 0);
            String hostSignature = props.getProperty("hostSignature", "");
            int strikes = parseInt(props.getProperty("strikes"), 0);
            boolean disabled = Boolean.parseBoolean(props.getProperty("disabled", "false"));
            long resetEpoch = parseLong(props.getProperty("resetEpoch"), 0L);
            return new State(moduleVersion, hostSignature, strikes, disabled, resetEpoch);
        } catch (Throwable error) {
            logWarn("CRASH_GUARD_READ_FAILED file=" + file.getAbsolutePath(), error);
            return State.empty();
        }
    }

    /** 一時ファイルへの書込・fd.sync()・原子リネームでクラッシュ耐性を確保して保存する。 */
    public static boolean writeState(File file, State state) {
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
                logWarn("CRASH_GUARD_MKDIR_FAILED dir=" + parent.getAbsolutePath(), null);
                return false;
            }
            Properties props = new Properties();
            props.setProperty("moduleVersion", String.valueOf(state.moduleVersion));
            props.setProperty("hostSignature", state.hostSignature);
            props.setProperty("strikes", String.valueOf(state.strikes));
            props.setProperty("disabled", String.valueOf(state.disabled));
            props.setProperty("resetEpoch", String.valueOf(state.resetEpoch));

            File tempFile = new File(parent, file.getName() + "." + System.nanoTime() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                props.store(fos, "FjHomeTweaks CrashGuard");
                fos.flush();
                fos.getFD().sync();
            }
            if (!tempFile.renameTo(file)) {
                logWarn(
                        "CRASH_GUARD_RENAME_FAILED from=" + tempFile.getAbsolutePath()
                                + " to=" + file.getAbsolutePath(),
                        null
                );
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
                return false;
            }
            return true;
        } catch (Throwable error) {
            logWarn("CRASH_GUARD_WRITE_FAILED file=" + file.getAbsolutePath(), error);
            return false;
        }
    }

    private interface LockAction<T> {
        T run();
    }

    private static <T> T withFileLock(File file, LockAction<T> action) {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File lockFile = new File(parent, file.getName() + ".lock");
        FileOutputStream lockStream;
        try {
            lockStream = new FileOutputStream(lockFile);
        } catch (Throwable error) {
            logWarn("CRASH_GUARD_LOCK_OPEN_FAILED file=" + lockFile.getAbsolutePath(), error);
            return action.run();
        }
        try (FileOutputStream stream = lockStream) {
            FileLock lock = null;
            try {
                lock = stream.getChannel().lock();
            } catch (Throwable error) {
                logWarn("CRASH_GUARD_LOCK_FAILED file=" + lockFile.getAbsolutePath(), error);
            }
            try {
                return action.run();
            } finally {
                if (lock != null) {
                    try {
                        lock.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
            return action.run();
        }
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String safeFingerprint() {
        try {
            return Build.FINGERPRINT != null ? Build.FINGERPRINT : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int safeSdkInt() {
        try {
            return Build.VERSION.SDK_INT;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void logWarn(String message, Throwable error) {
        try {
            if (error != null) {
                Log.w(TweaksConfig.LOG_TAG, message, error);
            } else {
                Log.w(TweaksConfig.LOG_TAG, message);
            }
        } catch (Throwable ignored) {
        }
    }
}
