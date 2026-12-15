package net.ryuya_dev.fjhometweaks.config

/**
 * FjHome Tweaks 全体で共有する設定キー・パッケージ名・既定値の定義。
 */
object TweaksConfig {
    /** 対象ランチャーのパッケージ名（FCNT arrowsホーム / FjHome） */
    const val TARGET_PACKAGE = "com.fujitsu.mobile_phone.fjhome"

    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    const val MPW_PACKAGE = "jp.kamesan.android.multiple_picture_wallpaper_2"
    val requiredScopePackages = setOf(TARGET_PACKAGE, SYSTEMUI_PACKAGE)
    val scopePackages = requiredScopePackages + MPW_PACKAGE

    const val KEY_MPW_RESIZE_FIX = "mpw_resize_fix"
    const val DEFAULT_MPW_RESIZE_FIX = true

    const val KEY_PARALLEL_LAUNCH_ANIMATION = "parallel_launch_animation"
    const val DEFAULT_PARALLEL_LAUNCH_ANIMATION = true

    /** libxposed RemotePreferences のグループ名 */
    const val PREFS_GROUP = "fjhome_tweaks"

    /** ログ出力用タグ */
    const val LOG_TAG = "FjHomeTweaks"

    /** クラッシュガード手動解除エポック（UI 側で現在時刻を保存するとガードを即時解除） */
    const val KEY_CRASH_GUARD_RESET_EPOCH = "crash_guard_reset_epoch"

    /** 機能キー: AOSP 標準のアプリアイコン起動アニメーションを復活 */
    const val KEY_RESTORE_OPEN_ANIMATION = "restore_open_animation"

    /** 既定値: 起動アニメーション復活は有効 */
    const val DEFAULT_RESTORE_OPEN_ANIMATION = true

    internal inline fun parallelAnimationEnabled(read: (String, Boolean) -> Boolean): Boolean =
        read(KEY_RESTORE_OPEN_ANIMATION, DEFAULT_RESTORE_OPEN_ANIMATION) &&
            read(KEY_PARALLEL_LAUNCH_ANIMATION, DEFAULT_PARALLEL_LAUNCH_ANIMATION)
}
