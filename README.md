# arrows FjHome Tweaks (`arrows-m08-fjhome-tweaks`)

FCNT **arrows Alpha（M08 / Android 16）** の純正ランチャー **arrowsホーム（`com.fujitsu.mobile_phone.fjhome`）** を、純正 APK・システム署名のまま拡張する **Vector（libxposed API 102）** モジュール＆設定アプリです。

Material 3 の設定画面から各拡張機能を個別 ON/OFF でき、`libxposed` の `RemotePreferences` 経由で arrowsホームと SystemUI へ即時反映します。

## 現在の搭載機能

### アニメーション
- **アプリ起動アニメーションを復活**（`即時反映`）
  - 純正 `FjHome.apk` の `QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)` で `ClipReveal` に差し替えられている AOSP Quickstep 標準のアイコン起点起動アニメーション（`QuickstepLaunch`）を復活させます。
  - 設定画面でスイッチを切り替えると、`arrowsホーム` の再起動なしで次のアプリアイコンタップから即座に反映されます。
- **並列・割り込み対応アプリ起動アニメーション**（`即時反映`）
  - One UI 風にアプリとホームのライブサーフェスを並列描画します。`MethodHandle.invokeExact` によるゼロアロケーション描画・VSync に合わせたサーフェス更新・解析解バネ・純正 `FloatingIconView` による不透明モーフィング・ホーム縮小連動のアイコン座標補正・上端アンカークロップ・弧軌跡・ソフトシャドウを備えています。
  - 起動途中に画面下端から上へスワイプすると、指の動きに合わせてアニメーションをスクラブし、そのまま逆再生でホームへ戻れます。
  - 逆再生中に同じアイコンを再タップするとアプリを開き直せます。別のアプリアイコンをタップすると、元のアプリを縮めながら次のアプリを開き、2 タスクを同時に切り替えます。
  - ホームに戻る途中でも、ホーム画面・ドック・開いているフォルダ内のアプリアイコンをタップできます。閉じているアプリと同じタスクを開く場合は、ホームへの復帰が完了してから一度だけ起動します。
  - アプリをホームへ閉じるアニメーションの再生中に別のアプリアイコンをタップすると、閉じアニメーションを継続したまま純正のアイコン起点起動アニメーション（`QuickstepTransitionManager` + `FloatingIconView`）で次のアプリを同時再生し、さらに別アプリへ連続切替（元アイコンへの逆再生を伴う）することもできます。

### 壁紙
- **MultiplePictureWallpaper 回転・黒画面対策**（`即時反映`）
  - `MultiplePictureWallpaper`（`jp.kamesan.android.multiple_picture_wallpaper_2`）利用時、画面回転やサーフェスサイズ変更に伴う一時的な黒画面暗転やアスペクト比歪みによる引き伸ばしをキャッシュ壁紙と CenterCrop で抑制します（任意スコープ：未インストール端末では読み込まれません）。

## アプデ耐性・ホットリロード・安全性・軽量化

- **Vector API 102 自動ホットリロード対応**
  - [`FjHomeTweaksModule.kt`](app/src/main/java/net/ryuya_dev/fjhometweaks/hook/FjHomeTweaksModule.kt) で `onHotReloading` / `onHotReloaded` を実装し、旧フックの処理停止・後片付け・解除を終えてから新しいフックを登録します。更新中は一時的に純正の動作に戻ります。
  - APK 更新後に設定画面を開くと、更新待ちの対象を自動で再読込します。root 許可時は事前に `vectord` の保持 FD と純正 ART の一致を確認します。root 未許可でも通常起動中は再読込と設定変更ができます。
  - `RESTARTED` はソフト再起動を検知した状態です。再読込と DexKit 解析を停止するため、端末を完全再起動してください。
  - `CONTAMINATED` の場合は APK 更新・コンパイル・再読込を中止し、端末を完全再起動してください。メモリの回復やクラッシュ保護のリセットでは解除されません。
- **DexKit 2.3 バイトコード解析＋永続キャッシュ**（[`DexFeatureCache.kt`](app/src/main/java/net/ryuya_dev/fjhometweaks/dex/DexFeatureCache.kt)）
  - 起動オプションの取得処理を宣言クラス、引数、戻り値、`ActivityOptions.makeRemoteAnimation` などの呼び出しから特定します。対象を確認できない場合は純正の動作を維持します。
  - 解決結果は DE ストレージ専用ディレクトリへ原子書込でキャッシュし、2 回目以降の起動ではメインスレッドを止めず 1ms 未満で即時フックします（OS・FjHome・モジュール更新時は自動再解析）。
- **バージョン認識型 CrashGuard（自動セーフモード）**（[`CrashGuard.kt`](app/src/main/java/net/ryuya_dev/fjhometweaks/guard/CrashGuard.kt)）
  - 起動試行を FileLock + `fd.sync()` + 原子リネームで記録し、フック登録後 10 秒間の安定稼働確認前に連続 3 回クラッシュした場合は自動でセーフモードへ移行して全フックを停止します。
  - OS / FjHome / モジュールの更新で自動解除されるほか、アプリ UI の「クラッシュ保護をリセット」ボタンから手動解除も可能です。
  - 同一プロセスでのホットリロードは起動回数に含めません。OS の終了履歴から低メモリによる終了と確認できた場合は一時停止します。
- **メモリ不足・ファイル記述子の枯渇対策**
  - リソース不足を検知すると対象プロセスのフックを一時停止し、メモリやファイル記述子に 30 秒間余裕が続くと自動で再開します。クラッシュ保護の手動リセットは不要です。
  - 壁紙のコピーは作成中の分を含めて合計 64 MiB までとし、メモリ圧迫時はキャッシュを解放します。
- **R8 Full Mode 最適化 & パッケージ軽量化**
  - `-optimizationpasses 5` / `-allowaccessmodification` / `-repackageclasses 'o'` / `android.r8.optimizedResourceShrinking=true` に加え、Vector・AIDL・DexKit JNI 境界のみを厳密に保持し、不要なメタファイル・ABI を徹底除外しています。

## 対応環境

- 端末: FCNT arrows Alpha（M08 / Android 16 / SDK 36 / arm64-v8a）
- フレームワーク: **Vector**（libxposed **API 102** / ホットリロード対応）
- 対象スコープ: `com.fujitsu.mobile_phone.fjhome`、`com.android.systemui`（任意: `jp.kamesan.android.multiple_picture_wallpaper_2`、`staticScope=true`）

## インストールと有効化

1. [Releases](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases) から最新 APK を取得し、このリポジトリで `scripts/safe-install.sh -s <端末シリアル> <APKのパス>` を実行してください。導入直前の検査には端末の root 権限が必要です。検査不能の場合も導入は中止されます。
2. **Vector Manager** で **arrows FjHome Tweaks** を有効化（arrowsホームと SystemUI が自動でスコープに入ります）
3. 初回のみ arrowsホームと SystemUI を再起動（旧版から SystemUI スコープが追加された場合も一度再起動してください。以降の更新は設定画面を開いて検査後に反映します）
4. **arrows FjHome Tweaks** アプリを開き、Vector 接続・クラッシュ保護・DexKit 解決状態を確認して各機能を ON/OFF

## ビルド方法

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew assembleRelease
```

## ライセンス

[MIT License](LICENSE)
