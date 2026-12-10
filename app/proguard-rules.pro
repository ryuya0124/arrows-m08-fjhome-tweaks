# Vector (libxposed API 102) のエントリーポイントクラスを保持
-keep class net.ryuya_dev.fjhometweaks.hook.FjHomeTweaksModule {
    public <init>();
    public void onModuleLoaded(...);
    public void onPackageReady(...);
}
-keep class net.ryuya_dev.fjhometweaks.hook.** { *; }

# libxposed service・GuardStatusProvider を保持
-keep class io.github.libxposed.service.** { *; }
-keep class net.ryuya_dev.fjhometweaks.guard.GuardStatusProvider { *; }

# DexKit JNI メソッドを保持
-keep class org.luckypray.dexkit.DexKitBridge {
    native <methods>;
}
-keep class org.luckypray.dexkit.DexKitBridge$* { *; }

# compileOnly の libxposed API / annotation に関する警告を抑止
-dontwarn io.github.libxposed.**
-dontwarn org.luckypray.dexkit.**
