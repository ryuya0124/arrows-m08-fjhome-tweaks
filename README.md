# FjHome Tweaks (`arrows-m08-fjhome-tweaks`)

FCNT **arrows Alpha（M08 / Android 16）** の純正ランチャー **arrowsホーム（`com.fujitsu.mobile_phone.fjhome`）** を、純正 APK・システム署名のまま拡張する **Vector（libxposed API 102）** モジュール＆設定アプリです。

Material 3 の設定画面から各拡張機能を個別 ON/OFF でき、`libxposed` の `RemotePreferences` 経由で arrowsホームと SystemUI へ即時反映します。

## 現在の搭載機能

### アニメーション
- **アプリ起動アニメーションを復活**（`即時反映`）
  - 純正 `FjHome.apk` の `QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)` で `ClipReveal` に差し替えられている AOSP Quickstep 標準のアイコン起点起動アニメーション（`QuickstepLaunch`）を復活させます。
  - 設定画面でスイッチを切り替えると、`arrowsホーム` の再起動なしで次のアプリアイコンタップから即座に反映されます。
- **並列・割り込み対応アプリ起動アニメーション**（`即時反映`）
  - One UI 風にアプリとホームのライブサーフェスを並列描画します。`MethodHandle.invokeExact` によるゼロアロケーション描画・VSync / RenderThread 同期・解析解バネ・純正 `FloatingIconView` による不透明モーフィング・ホーム縮小連動のアイコン座標補正・上端アンカークロップ・弧軌跡・ソフトシャドウを備えています。
  - 起動途中に画面下端から上へスワイプすると、指の動きに合わせてアニメーションをスクラブし、そのまま逆再生でホームへ戻れます。
  - 逆再生中に同じアイコンを再タップするとアプリを開き直せます。別のアプリアイコンをタップすると、元のアプリを縮めながら次のアプリを開き、2 タスクを同時に切り替えます。
  - アプリをホームへ閉じるアニメーションの再生中に別のアプリアイコンをタップすると、閉じアニメーションを継続したまま純正のアイコン起点起動アニメーション（`QuickstepTransitionManager` + `FloatingIconView`）で次のアプリを同時再生し、さらに別アプリへ連続切替（元アイコンへの逆再生を伴う）することもできます。

### 壁紙
- **MultiplePictureWallpaper 回転・黒画面対策**（`即時反映`）
  - `MultiplePictureWallpaper`（`jp.kamesan.android.multiple_picture_wallpaper_2`）利用時、画面回転やサーフェスサイズ変更に伴う一時的な黒画面暗転やアスペクト比歪みによる引き伸ばしをキャッシュ壁紙と CenterCrop で抑制します（任意スコープ：未インストール端末では読み込まれません）。

## アプデ耐性・ホットリロード・安全性・軽量化

- **Vector API 102 自動ホットリロード対応**（`autoHotReload=true`）
  - [`FjHomeTweaksModule.kt`](app/src/main/java/net/ryuya_dev/fjhometweaks/hook/FjHomeTweaksModule.kt) で `onHotReloading` / `onHotReloaded` を実装し、新世代フックの組み込み完了後に旧フックを無停止解除します。
  - モジュール APK の上書き更新時に Vector デーモン側の `autoHotReload=true` と `MY_PACKAGE_REPLACED` / サービス接続時の STALE 検知が連携し、ボタン操作なしで `arrowsホーム` と SystemUI へ自動ホットリロードします。
- **DexKit 2.3 バイトコード解析＋永続キャッシュ**（[`DexFeatureCache.kt`](app/src/main/java/net/ryuya_dev/fjhometweaks/dex/DexFeatureCache.kt)）
  - クラス名・メソッド名・フィールド名に依存せず、`ActivityOptions.makeRemoteAnimation` と `makeClipRevealAnimation` の呼び出し構造と戻り値ラッパーの型構造から自動特定するため、将来の OS OTA や R8 難読化に耐性を持ちます。
  - 解決結果は DE ストレージ専用ディレクトリへ原子書込でキャッシュし、2 回目以降の起動ではメインスレッドを止めず 1ms 未満で即時フックします（OS・FjHome・モジュール更新時は自動再解析）。
- **バージョン認識型 CrashGuard（自動セーフモード）**（[`CrashGuard.kt`](app/src/main/java/net/ryuya_dev/fjhometweaks/guard/CrashGuard.kt)）
  - 起動試行を FileLock + `fd.sync()` + 原子リネームで記録し、10 秒間の安定稼働確認前に連続 3 回クラッシュした場合は自動でセーフモードへ移行して全フックを停止します。
  - OS / FjHome / モジュールの更新で自動解除されるほか、アプリ UI の「クラッシュ保護をリセット」ボタンから手動解除も可能です。
- **R8 Full Mode 最適化 & パッケージ軽量化**
  - `-optimizationpasses 5` / `-allowaccessmodification` / `-repackageclasses 'o'` / `android.r8.optimizedResourceShrinking=true` に加え、Vector・AIDL・DexKit JNI 境界のみを厳密に保持し、不要なメタファイル・ABI を徹底除外しています。

## 対応環境

- 端末: FCNT arrows Alpha（M08 / Android 16 / SDK 36 / arm64-v8a）
- フレームワーク: **Vector**（libxposed **API 102** / ホットリロード対応）
- 対象スコープ: `com.fujitsu.mobile_phone.fjhome`、`com.android.systemui`（任意: `jp.kamesan.android.multiple_picture_wallpaper_2`、`staticScope=true`）

## インストールと有効化

1. [Releases](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases) から最新 APK をインストール
2. **Vector Manager** で **FjHome Tweaks** を有効化（arrowsホームと SystemUI が自動でスコープに入ります）
3. 初回のみ arrowsホームと SystemUI を再起動（旧版から SystemUI スコープが追加された場合も一度再起動してください。以降の更新は自動ホットリロードで反映されます）
4. **FjHome Tweaks** アプリを開き、Vector 接続・クラッシュ保護・DexKit 解決状態を確認して各機能を ON/OFF

## ビルド方法

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew assembleRelease
```

## ライセンス

[MIT License](LICENSE)
