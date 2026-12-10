package net.ryuya_dev.fjhometweaks.guard;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * FjHome プロセスから報告されたクラッシュガード状態および DexKit 解決ソースを
 * DE ストレージへ永続化し、設定 UI から参照できるようにするストア。
 */
public final class GuardStatusStore {

    private static final String PREFS_NAME = "crash_guard_status";

    private static final String KEY_HAS_REPORT = "has_report";
    private static final String KEY_BLOCKED = "blocked";
    private static final String KEY_STRIKES = "strikes";
    private static final String KEY_MODULE_VERSION = "module_version";
    private static final String KEY_RESET_EPOCH = "reset_epoch";
    private static final String KEY_UPDATED_AT = "updated_at";
    private static final String KEY_RESOLVER_SOURCE = "resolver_source";

    /** UI 表示用のクラッシュガード状態スナップショット。 */
    public static final class Snapshot {
        public final boolean hasReport;
        public final boolean blocked;
        public final int strikes;
        public final int moduleVersion;
        public final long resetEpoch;
        public final long updatedAt;
        public final String resolverSource;

        public Snapshot(
                boolean hasReport,
                boolean blocked,
                int strikes,
                int moduleVersion,
                long resetEpoch,
                long updatedAt,
                String resolverSource
        ) {
            this.hasReport = hasReport;
            this.blocked = blocked;
            this.strikes = strikes;
            this.moduleVersion = moduleVersion;
            this.resetEpoch = resetEpoch;
            this.updatedAt = updatedAt;
            this.resolverSource = resolverSource != null ? resolverSource : "";
        }

        /** 現在のモジュールバージョンと手動リセットエポックに照らしてブロック中か判定する。 */
        public boolean isActiveBlocked(int currentModuleVersion, long currentResetEpoch) {
            if (!hasReport || !blocked) {
                return false;
            }
            if (moduleVersion != currentModuleVersion) {
                return false;
            }
            return currentResetEpoch <= 0L || resetEpoch >= currentResetEpoch;
        }
    }

    private GuardStatusStore() {
    }

    private static SharedPreferences preferences(Context context) {
        return context.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** ホストプロセスから報告された状態を同期書込で永続化する。 */
    public static synchronized boolean saveReport(
            Context context,
            boolean blocked,
            int strikes,
            int moduleVersion,
            long resetEpoch,
            String resolverSource
    ) {
        if (moduleVersion <= 0) {
            return false;
        }
        int clampedStrikes = Math.max(0, Math.min(100, strikes));
        long safeEpoch = Math.max(0L, resetEpoch);
        String safeSource = resolverSource != null ? resolverSource : "";

        return preferences(context).edit()
                .putBoolean(KEY_HAS_REPORT, true)
                .putBoolean(KEY_BLOCKED, blocked)
                .putInt(KEY_STRIKES, clampedStrikes)
                .putInt(KEY_MODULE_VERSION, moduleVersion)
                .putLong(KEY_RESET_EPOCH, safeEpoch)
                .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                .putString(KEY_RESOLVER_SOURCE, safeSource)
                .commit();
    }

    /** 現在の保存状態を読み取る。 */
    public static synchronized Snapshot readSnapshot(Context context) {
        SharedPreferences prefs = preferences(context);
        return new Snapshot(
                prefs.getBoolean(KEY_HAS_REPORT, false),
                prefs.getBoolean(KEY_BLOCKED, false),
                prefs.getInt(KEY_STRIKES, 0),
                prefs.getInt(KEY_MODULE_VERSION, 0),
                prefs.getLong(KEY_RESET_EPOCH, 0L),
                prefs.getLong(KEY_UPDATED_AT, 0L),
                prefs.getString(KEY_RESOLVER_SOURCE, "")
        );
    }

    /** 手動リセット時に保存済みブロック状態をクリアする。 */
    public static synchronized boolean clearAll(Context context) {
        return preferences(context).edit().clear().commit();
    }
}
