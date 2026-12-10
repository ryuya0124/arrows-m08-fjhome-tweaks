package net.ryuya_dev.fjhometweaks.ui

import android.app.Application
import com.google.android.material.color.DynamicColors

/**
 * FjHome Tweaks の Application クラス。
 * Material 3 Dynamic Color の適用と libxposed XposedService の監視初期化を行う。
 */
class FjHomeTweaksApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        VectorServiceHolder.initialize()
    }
}
