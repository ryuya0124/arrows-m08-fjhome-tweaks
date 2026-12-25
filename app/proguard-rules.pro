# ==============================================================================
# FjHome Tweaks R8 Full Mode 最適化ルール
# ==============================================================================

# 積極的なインライン化・アクセス最適化・内部パッケージ集約を有効化
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'o'

# デバッグ・詳細ログのみリリースから除去（診断用の i / w / e は保持）
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Vector (libxposed API 102) のエントリーポイントとライフサイクルメソッドのみ保持
-keep class net.ryuya_dev.fjhometweaks.hook.FjHomeTweaksModule {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
    public boolean onHotReloading(io.github.libxposed.api.XposedModuleInterface$HotReloadingParam);
    public void onHotReloaded(io.github.libxposed.api.XposedModuleInterface$HotReloadedParam);
}

# Android Manifest 登録コンポーネント
-keep class net.ryuya_dev.fjhometweaks.guard.GuardStatusProvider { *; }
-keep class io.github.libxposed.service.XposedProvider { *; }

# libxposed service の Binder / AIDL / Parcelable 境界のみ保持
-keep class io.github.libxposed.service.XposedServiceHelper {
    static void onBinderReceived(android.os.IBinder);
}
-keep interface io.github.libxposed.service.IXposedService { *; }
-keep interface io.github.libxposed.service.IXposedScopeCallback { *; }
-keep interface io.github.libxposed.service.IHotReloadCallback { *; }
-keep class io.github.libxposed.service.I*$Stub { *; }
-keep class io.github.libxposed.service.I*$Stub$Proxy { *; }
-keep class io.github.libxposed.service.* implements android.os.Parcelable {
    public static final ** CREATOR;
}

# DexKit JNI (libdexkit.so) から直接参照される native メソッドのみ保持
-keep class org.luckypray.dexkit.DexKitBridge {
    native <methods>;
}
-keep class org.luckypray.dexkit.util.NativeReflect {
    native <methods>;
}

# compileOnly 依存に対する警告抑止
-dontwarn io.github.libxposed.**
-dontwarn org.luckypray.dexkit.**

# 実機の Binder スタブから呼び出されるコールバックを保持する
-keepclassmembers class * extends android.window.IRecentsAnimationRunner$Stub {
    public void onAnimationStart(...);
    public void onAnimationCanceled(...);
    public void onTasksAppeared(...);
}

# 実機の遷移スタブ経由で呼ばれる独自トランザクションと純正コールバックを保持する
-keepclassmembers class * extends android.window.IRemoteTransition$Stub {
    public boolean onTransact(int, android.os.Parcel, android.os.Parcel, int);
    public void startAnimation(...);
    public void mergeAnimation(...);
    public void takeOverAnimation(...);
    public void onTransitionConsumed(...);
}
