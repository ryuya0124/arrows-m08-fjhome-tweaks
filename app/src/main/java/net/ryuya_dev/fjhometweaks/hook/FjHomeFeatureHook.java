package net.ryuya_dev.fjhometweaks.hook;

import org.luckypray.dexkit.DexKitBridge;

import java.util.Map;

/**
 * FjHome 向け個別拡張機能フックの共通インターフェース。
 * 各機能は DexKit によるバイトコード解析（アプデ耐性）と、
 * 解決済みバインディングを用いたフック組み込みを独立して実装する。
 */
public interface FjHomeFeatureHook {

    /** ログおよびキャッシュ識別用の機能 ID を返す。 */
    String getFeatureId();

    /**
     * DexKit を用いて難読化・アプデ耐性のあるターゲット情報（メソッドディスクリプタ等）を解析する。
     *
     * @param bridge 対象 APK を開いた DexKitBridge
     * @return キャッシュへ永続化するバインディング Map（未検出時は null または空）
     */
    Map<String, String> scanDexBindings(DexKitBridge bridge) throws Throwable;

    /**
     * 対象ランチャープロセスへフックを登録する。
     *
     * @param context     Xposed API・ClassLoader・RemotePreferences を保持するコンテキスト
     * @param dexBindings DexKit キャッシュまたはスキャンで解決されたバインディング（空の場合はフォールバック解決）
     * @return フック登録に成功した場合は true
     */
    boolean install(HookContext context, Map<String, String> dexBindings) throws Throwable;
}
