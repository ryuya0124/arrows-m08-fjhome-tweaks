# FjHome Tweaks (`arrows-m08-fjhome-tweaks`)

FCNT **arrows Alpha（M08 / Android 16）** の純正ランチャー **arrowsホーム（`com.fujitsu.mobile_phone.fjhome`）** を、純正 APK・システム署名のまま拡張する **Vector（libxposed API 102）** モジュール＆設定アプリです。

Material 3 の設定画面から各拡張機能を個別 ON/OFF でき、`libxposed` の `RemotePreferences` 経由でランチャープロセスへ設定を連携します。

## 現在の搭載機能

### アニメーション
- **アプリ起動アニメーションを復活**（`即時反映`）
  - 純正 `FjHome.apk` の `QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)` で `ClipReveal` に差し替えられている AOSP Quickstep 標準のアイコン起点起動アニメーション（`QuickstepLaunch`）を復活させます。
  - 設定画面でスイッチを切り替えると、`arrowsホーム` の再起動なしで次のアプリアイコンタップから即座に反映されます。

## アプデ耐性 & 安全性（DexKit + CrashGuard）

- **DexKit 2.3 バイトコード解析＋永続キャッシュ**（[`DexFeatureCache.java`](app/src/main/java/net/ryuya_dev/fjhometweaks/dex/DexFeatureCache.java)）
  - クラス名・メソッド名・フィールド名に依存せず、`ActivityOptions.makeRemoteAnimation` と `makeClipRevealAnimation` の呼び出し構造と戻り値ラッパーの型構造から自動特定するため、将来の OS OTA や R8 難読化に耐性を持ちます。
  - 解決結果は DE ストレージ専用ディレクトリへ原子書込でキャッシュし、2 回目以降の起動ではメインスレッドを止めず 1ms 未満で即時フックします（OS・FjHome・モジュール更新時は自動再解析）。
- **バージョン認識型 CrashGuard（自動セーフモード）**（[`CrashGuard.java`](app/src/main/java/net/ryuya_dev/fjhometweaks/guard/CrashGuard.java)）
  - 起動試行を FileLock + `fd.sync()` + 原子リネームで記録し、10 秒間の安定稼働確認前に連続 3 回クラッシュした場合は自動でセーフモードへ移行して全フックを停止します。
  - OS / FjHome / モジュールの更新で自動解除されるほか、アプリ UI の「クラッシュ保護をリセット」ボタンから手動解除も可能です。
  - 実行時例外が連続した際も機能単位のサーキットブレーカーで自動停止し、ランチャーのクラッシュループを防ぎます。

## 拡張しやすい設計

- 機能メタデータ定義: [`TweakRegistry.java`](app/src/main/java/net/ryuya_dev/fjhometweaks/config/TweakRegistry.java)（カテゴリ・タイトル・説明・即時反映フラグを一元管理し、設定画面 UI を動的生成）
- 機能フック単位の分離: [`FjHomeFeatureHook.java`](app/src/main/java/net/ryuya_dev/fjhometweaks/hook/FjHomeFeatureHook.java) インターフェースで機能ごとに DexKit スキャンとフック実装を分離

## 対応環境

- 端末: FCNT arrows Alpha（M08 / Android 16 / SDK 36 / arm64-v8a）
- フレームワーク: **Vector**（libxposed **API 102** 対応）
- 対象スコープ: `com.fujitsu.mobile_phone.fjhome`（`staticScope=true` で自動固定）

## インストールと有効化

1. [Releases](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases) から最新 APK をインストール
2. **Vector Manager** で **FjHome Tweaks** を有効化（スコープ `arrowsホーム` は自動設定済み）
3. `arrowsホーム`（`com.fujitsu.mobile_phone.fjhome`）を一度強制停止して再起動（アプリ内の「arrowsホーム情報」ボタンから設定画面へ直接移動できます）
4. **FjHome Tweaks** アプリを開き、Vector 接続・クラッシュ保護・DexKit 解決状態を確認して各機能を ON/OFF

## ビルド方法

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew assembleRelease
```

署名付きビルドを行う場合は、`~/.android/keystores/arrows-m08-fjhome-tweaks-signing.properties`（または環境変数 `FJHOME_TWEAKS_SIGNING_PROPS`）に以下を配置してください。

```properties
storeFile=/path/to/arrows-m08-fjhome-tweaks-release.jks
storePassword=...
keyAlias=fjhometweaks
keyPassword=...
```

## ライセンス

[MIT License](LICENSE)
