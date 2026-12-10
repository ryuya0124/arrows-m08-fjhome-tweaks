package net.ryuya_dev.fjhometweaks.config

/**
 * ランチャー拡張機能のメタデータ定義。
 * 新しい拡張機能を追加する際は [TweakRegistry] に本オブジェクトを登録する。
 */
data class TweakDescriptor(
    /** RemotePreferences の設定キー */
    val prefKey: String,
    /** カテゴリ名の文字列リソース ID */
    val categoryResId: Int,
    /** 機能タイトルの文字列リソース ID */
    val titleResId: Int,
    /** 機能説明の文字列リソース ID */
    val summaryResId: Int,
    /** 初期状態で有効かどうか */
    val defaultEnabled: Boolean,
    /** FjHome 再起動なしで即時反映されるかどうか */
    val liveApply: Boolean,
)
