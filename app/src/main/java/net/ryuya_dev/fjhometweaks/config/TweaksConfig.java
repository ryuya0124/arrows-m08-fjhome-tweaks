package net.ryuya_dev.fjhometweaks.config;

/**
 * FjHome Tweaks 全体で共有する設定キー・パッケージ名・既定値の定義。
 */
public final class TweaksConfig {

    /** 対象ランチャーのパッケージ名（FCNT arrowsホーム / FjHome） */
    public static final String TARGET_PACKAGE = "com.fujitsu.mobile_phone.fjhome";

    /** libxposed RemotePreferences のグループ名 */
    public static final String PREFS_GROUP = "fjhome_tweaks";

    /** ログ出力用タグ */
    public static final String LOG_TAG = "FjHomeTweaks";

    /** クラッシュガード手動解除エポック（UI 側で現在時刻を保存するとガードを即時解除） */
    public static final String KEY_CRASH_GUARD_RESET_EPOCH = "crash_guard_reset_epoch";

    /** 機能キー: AOSP 標準のアプリアイコン起動アニメーションを復活 */
    public static final String KEY_RESTORE_OPEN_ANIMATION = "restore_open_animation";

    /** 既定値: 起動アニメーション復活は有効 */
    public static final boolean DEFAULT_RESTORE_OPEN_ANIMATION = true;

    private TweaksConfig() {
    }
}
