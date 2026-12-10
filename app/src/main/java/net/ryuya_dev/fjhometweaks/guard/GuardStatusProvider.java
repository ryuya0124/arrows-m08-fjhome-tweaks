package net.ryuya_dev.fjhometweaks.guard;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import net.ryuya_dev.fjhometweaks.BuildConfig;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * FjHome プロセスからクラッシュガード状態および DexKit 解決結果の報告を受け取る
 * 専用 ContentProvider。
 *
 * <p>対象ランチャー（{@code com.fujitsu.mobile_phone.fjhome}）または自アプリ自身以外の
 * 呼び出し元 UID は {@link SecurityException} で拒否する。</p>
 */
public final class GuardStatusProvider extends ContentProvider {

    public static final String METHOD_REPORT_GUARD = "report_guard";
    public static final String KEY_BLOCKED = "blocked";
    public static final String KEY_STRIKES = "strikes";
    public static final String KEY_MODULE_VERSION = "module_version";
    public static final String KEY_RESET_EPOCH = "reset_epoch";
    public static final String KEY_RESOLVER_SOURCE = "resolver_source";

    /** ContentProvider 呼び出し URI を返す。 */
    public static Uri contentUri() {
        return Uri.parse("content://" + BuildConfig.APPLICATION_ID + ".guard");
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (ctx == null) {
            return null;
        }
        enforceCallerAuthorized(ctx);

        if (METHOD_REPORT_GUARD.equals(method) && extras != null) {
            boolean blocked = extras.getBoolean(KEY_BLOCKED, false);
            int strikes = extras.getInt(KEY_STRIKES, 0);
            int moduleVersion = extras.getInt(KEY_MODULE_VERSION, 0);
            long resetEpoch = extras.getLong(KEY_RESET_EPOCH, 0L);
            String resolverSource = extras.getString(KEY_RESOLVER_SOURCE, "");

            GuardStatusStore.saveReport(
                    ctx,
                    blocked,
                    strikes,
                    moduleVersion,
                    resetEpoch,
                    resolverSource
            );
            return new Bundle();
        }
        return null;
    }

    /** 呼び出し元 UID が自アプリまたは FjHome に一致するか厳密に検証する。 */
    private static void enforceCallerAuthorized(Context context) {
        int callingUid = Binder.getCallingUid();
        if (callingUid == Process.myUid()) {
            return;
        }
        try {
            PackageManager pm = context.getPackageManager();
            int fjHomeUid = pm.getPackageUid(TweaksConfig.TARGET_PACKAGE, 0);
            if (callingUid == fjHomeUid) {
                return;
            }
        } catch (Throwable error) {
            Log.w(TweaksConfig.LOG_TAG, "GUARD_PROVIDER_UID_LOOKUP_FAILED", error);
        }
        Log.w(
                TweaksConfig.LOG_TAG,
                "GUARD_PROVIDER_DENIED callingUid=" + callingUid + " myUid=" + Process.myUid()
        );
        throw new SecurityException("Unauthorized caller uid=" + callingUid);
    }

    @Override
    public Cursor query(
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder
    ) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
