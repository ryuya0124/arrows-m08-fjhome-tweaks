# FjHome Tweaks (`arrows-m08-fjhome-tweaks`)

FCNT **arrows Alpha（M08 / Android 16）** の純正ランチャー **arrowsホーム（`com.fujitsu.mobile_phone.fjhome`）** を、純正 APK・システム署名のまま拡張する **Vector（libxposed API 102）** モジュール＆設定アプリです。

Material 3 の設定画面から各拡張機能を個別 ON/OFF でき、`libxposed` の `RemotePreferences` 経由でランチャープロセスへ設定を連携します。

## 現在の搭載機能

### アニメーション
- **アプリ起動アニメーションを復活**（`即時反映`）
  - 純正 `FjHome.apk` の `QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)` で `ClipReveal` に差し替えられている AOSP Quickstep 標準のアイコン起点起動アニメーション（`QuickstepLaunch`）を復活させます。
  - 設定画面でスイッチを切り替えると、`arrowsホーム` の再起動なしで次のアプリアイコンタップから即座に反映されます。

## 拡張しやすい設計

- 機能メタデータ定義: [`TweakRegistry.java`](app/src/main/java/net/ryuya_dev/fjhometweaks/config/TweakRegistry.java)（カテゴリ・タイトル・説明・即時反映フラグを一元管理し、設定画面 UI を動的生成）
- 機能フック単位の分離: [`FjHomeFeatureHook.java`](app/src/main/java/net/ryuya_dev/fjhometweaks/hook/FjHomeFeatureHook.java) インターフェースで機能ごとに独立実装し、1 機能の例外が他機能に影響しない構成

## 対応環境

- 端末: FCNT arrows Alpha（M08 / Android 16 / SDK 36）
- フレームワーク: **Vector**（libxposed **API 102** 対応）
- 対象スコープ: `com.fujitsu.mobile_phone.fjhome`（`staticScope=true` で自動固定）

## インストールと有効化

1. [Releases](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases) から `arrows-m08-fjhome-tweaks-v1.0.0.apk` をインストール
2. **Vector Manager** で **FjHome Tweaks** を有効化（スコープ `arrowsホーム` は自動設定済み）
3. `arrowsホーム`（`com.fujitsu.mobile_phone.fjhome`）を一度強制停止して再起動（アプリ内の「arrowsホーム情報」ボタンから設定画面へ直接移動できます）
4. **FjHome Tweaks** アプリを開き、Vector 接続・FjHome フック稼働状態を確認して各機能を ON/OFF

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
