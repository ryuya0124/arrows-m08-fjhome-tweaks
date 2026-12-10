# Vector (libxposed API 102) のエントリーポイントクラスを保持
-keep class net.ryuya_dev.fjhometweaks.hook.FjHomeTweaksModule {
    public <init>();
    public void onPackageReady(...);
}
-keep class net.ryuya_dev.fjhometweaks.hook.** { *; }

# libxposed service の ContentProvider・Binder 関連を保持
-keep class io.github.libxposed.service.** { *; }

# compileOnly の libxposed API / annotation に関する警告を抑止
-dontwarn io.github.libxposed.**
