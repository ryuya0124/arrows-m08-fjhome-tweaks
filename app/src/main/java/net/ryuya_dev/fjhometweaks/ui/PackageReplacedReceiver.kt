package net.ryuya_dev.fjhometweaks.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * モジュール APK の上書き更新完了（`MY_PACKAGE_REPLACED`）を受け取り、
 * 管理画面での検査後に更新待ちの対象へ再読込を要求する。
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        VectorServiceHolder.initialize()
        VectorServiceHolder.triggerAutoHotReloadIfStale()
    }
}
