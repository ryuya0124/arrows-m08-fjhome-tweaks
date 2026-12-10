package net.ryuya_dev.fjhometweaks.hook;

/**
 * FjHome 向け個別拡張機能フックの共通インターフェース。
 * 今後新しいランチャー拡張機能を追加する際は本インターフェースを実装し、
 * {@link FjHomeTweaksModule} に登録する。
 */
public interface FjHomeFeatureHook {

    /** ログ出力用の機能識別子を返す。 */
    String getFeatureId();

    /**
     * 対象ランチャープロセスへフックを登録する。
     *
     * @param context Xposed API・ClassLoader・RemotePreferences を保持するコンテキスト
     */
    void install(HookContext context) throws Throwable;
}
