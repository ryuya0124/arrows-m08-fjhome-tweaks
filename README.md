# FjHome Anim Fix (`arrows-m08-fjhome-anim`)

FCNT **arrows Alpha（M08 / Android 16）** の純正ランチャー **arrowsホーム（`com.fujitsu.mobile_phone.fjhome`）** で無効化されている、AOSP Quickstep 標準の**アプリアイコン起動アニメーション**を復活させる **Vector（libxposed API 102）** モジュールです。

純正の `FjHome.apk` やシステム署名を一切書き換えず、既存のホーム配置・ジェスチャー・戻るアニメーションを維持したまま、開く・閉じる両方のアイコン起点アニメーションを有効にします。

## 原因と仕組み

`FjHome.apk` の `com.android.launcher3.QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)` には AOSP 標準の `AppLaunchAnimationRunner` / `composeIconLaunchAnimator` / `getOpeningWindowAnimators` がそのまま残っていますが、戻り値だけ FCNT 側で差し替えられています。

```java
// 1. AOSP 標準の RemoteAnimation ("QuickstepLaunch", 500ms) を構築し、リスナーと LaunchCookie まで設定済み
ActivityOptions remoteOptions = ActivityOptions.makeRemoteAnimation(...);
// 2. その後 ClipReveal を生成し、履歴以外からの起動時は ClipReveal 側を返してしまっている
ActivityOptions clipReveal = ActivityOptions.makeClipRevealAnimation(...);
if (isLaunchingFromRecents) {
    return new ActivityOptionsWrapper(remoteOptions, runnableList);
}
return new ActivityOptionsWrapper(clipReveal, runnableList);
```

本モジュールは次の 2 点だけを最小限にフックします。

1. `getActivityLaunchOptions` 実行中に呼ばれた `ActivityOptions.makeRemoteAnimation(...)` の戻り値をスレッドローカルで捕捉
2. `getActivityLaunchOptions` の戻り値が `ClipReveal` に差し替えられていた場合、`onEndCallback` を維持したまま捕捉済みの RemoteAnimation 版 `ActivityOptions` で `ActivityOptionsWrapper` を復元して返却

## 対応環境

- 端末: FCNT arrows Alpha（M08 / Android 16 / SDK 36）
- フレームワーク: **Vector**（libxposed **API 102** 対応）
- 対象スコープ: `com.fujitsu.mobile_phone.fjhome`（`staticScope=true` で自動固定）

## インストールと有効化

1. [Releases](https://github.com/ryuya0124/arrows-m08-fjhome-anim/releases) から `arrows-m08-fjhome-anim-v1.0.0.apk` をインストール
2. **Vector Manager** で **FjHome Anim Fix** を有効化（スコープ `arrowsホーム` は自動設定済み）
3. `arrowsホーム`（`com.fujitsu.mobile_phone.fjhome`）を強制停止して再起動

※ ランチャーアイコンは作成されません（アプリ一覧を汚しません）。

## ビルド方法

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew assembleRelease
```

署名付きビルドを行う場合は、`~/.android/keystores/arrows-m08-fjhome-anim-signing.properties`（または環境変数 `FJHOME_ANIM_SIGNING_PROPS`）に以下を配置してください。

```properties
storeFile=/path/to/arrows-m08-fjhome-anim-release.jks
storePassword=...
keyAlias=fjhomeanim
keyPassword=...
```

## ライセンス

[MIT License](LICENSE)
