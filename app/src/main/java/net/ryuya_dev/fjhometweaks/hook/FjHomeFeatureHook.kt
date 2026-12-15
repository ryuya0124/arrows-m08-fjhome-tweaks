package net.ryuya_dev.fjhometweaks.hook

import org.luckypray.dexkit.DexKitBridge

/**
 * FjHome 向け個別拡張機能フックの共通インターフェース。
 * 各機能は DexKit によるバイトコード解析（アプデ耐性）と、
 * 解決済みバインディングを用いたフック組み込みを独立して実装する。
 */
interface FjHomeFeatureHook {
    /** ログおよびキャッシュ識別用の機能 ID */
    val featureId: String

    /** 登録時に対象メソッドを DexKit の情報だけで復元できたか。 */
    val lastUsedDexBinding: Boolean get() = false

    /**
     * DexKit を用いて難読化・アプデ耐性のあるターゲット情報（メソッドディスクリプタ等）を解析する。
     *
     * @param bridge 対象 APK を開いた [DexKitBridge]
     * @return キャッシュへ永続化するバインディング Map（未検出時は null または空）
     */
    fun scanDexBindings(bridge: DexKitBridge): Map<String, String>?

    /**
     * 対象ランチャープロセスへフックを登録する。
     *
     * @param context Xposed API・ClassLoader・RemotePreferences を保持するコンテキスト
     * @param dexBindings DexKit キャッシュまたはスキャンで解決されたバインディング
     * @return フック登録に成功した場合は true
     */
    fun install(context: HookContext, dexBindings: Map<String, String>): Boolean
}
