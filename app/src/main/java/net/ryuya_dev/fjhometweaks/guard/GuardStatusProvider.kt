package net.ryuya_dev.fjhometweaks.guard

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

/**
 * FjHome プロセスからクラッシュガード状態および DexKit 解決結果の報告を受け取る専用 ContentProvider。
 *
 * 対象ランチャー（`com.fujitsu.mobile_phone.fjhome`）または自アプリ自身以外の
 * 呼び出し元 UID は [SecurityException] で拒否する。
 */
class GuardStatusProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        enforceCallerAuthorized(ctx)

        if (method == METHOD_REPORT_GUARD && extras != null) {
            val saved = GuardStatusStore.saveReport(
                context = ctx,
                blocked = extras.getBoolean(KEY_BLOCKED, false),
                strikes = extras.getInt(KEY_STRIKES, 0),
                moduleVersion = extras.getInt(KEY_MODULE_VERSION, 0),
                resetEpoch = extras.getLong(KEY_RESET_EPOCH, 0L),
                resolverSource = extras.getString(KEY_RESOLVER_SOURCE, ""),
            )
            return Bundle().apply { putBoolean(KEY_SAVED, saved) }
        }
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val METHOD_REPORT_GUARD = "report_guard"
        const val KEY_SAVED = "saved"
        const val KEY_BLOCKED = "blocked"
        const val KEY_STRIKES = "strikes"
        const val KEY_MODULE_VERSION = "module_version"
        const val KEY_RESET_EPOCH = "reset_epoch"
        const val KEY_RESOLVER_SOURCE = "resolver_source"

        /** ContentProvider 呼び出し URI を返す。 */
        fun contentUri(): Uri = Uri.parse("content://${BuildConfig.APPLICATION_ID}.guard")

        /** 呼び出し元 UID が自アプリまたは FjHome に一致するか厳密に検証する。 */
        private fun enforceCallerAuthorized(context: Context) {
            val callingUid = Binder.getCallingUid()
            if (callingUid == Process.myUid()) return

            val isFjHome =
                runCatching {
                        context.packageManager.getPackageUid(TweaksConfig.TARGET_PACKAGE, 0) ==
                            callingUid
                    }
                    .onFailure { error ->
                        Log.w(TweaksConfig.LOG_TAG, "GUARD_PROVIDER_UID_LOOKUP_FAILED", error)
                    }
                    .getOrDefault(false)

            if (isFjHome) return

            Log.w(
                TweaksConfig.LOG_TAG,
                "GUARD_PROVIDER_DENIED callingUid=$callingUid myUid=${Process.myUid()}",
            )
            throw SecurityException("Unauthorized caller uid=$callingUid")
        }
    }
}
