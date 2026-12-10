package net.ryuya_dev.fjhometweaks.config;

/**
 * ランチャー拡張機能のメタデータ定義。
 * 新しい拡張機能を追加する際は {@link TweakRegistry} に本オブジェクトを登録する。
 */
public final class TweakDescriptor {

    private final String prefKey;
    private final int categoryResId;
    private final int titleResId;
    private final int summaryResId;
    private final boolean defaultEnabled;
    private final boolean liveApply;

    public TweakDescriptor(
            String prefKey,
            int categoryResId,
            int titleResId,
            int summaryResId,
            boolean defaultEnabled,
            boolean liveApply
    ) {
        this.prefKey = prefKey;
        this.categoryResId = categoryResId;
        this.titleResId = titleResId;
        this.summaryResId = summaryResId;
        this.defaultEnabled = defaultEnabled;
        this.liveApply = liveApply;
    }

    /** RemotePreferences の設定キーを返す。 */
    public String getPrefKey() {
        return prefKey;
    }

    /** カテゴリ名の文字列リソース ID を返す。 */
    public int getCategoryResId() {
        return categoryResId;
    }

    /** 機能タイトルの文字列リソース ID を返す。 */
    public int getTitleResId() {
        return titleResId;
    }

    /** 機能説明の文字列リソース ID を返す。 */
    public int getSummaryResId() {
        return summaryResId;
    }

    /** 初期状態で有効かどうかを返す。 */
    public boolean isDefaultEnabled() {
        return defaultEnabled;
    }

    /** FjHome 再起動なしで即時反映されるかどうかを返す。 */
    public boolean isLiveApply() {
        return liveApply;
    }
}
