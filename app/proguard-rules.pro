# Vector (libxposed API 102) のエントリーポイントクラスを保持
-keep class net.ryuya_dev.fjhomeanim.FjHomeAnimModule {
    public <init>();
    public void onPackageReady(...);
}
-keep class net.ryuya_dev.fjhomeanim.FjHomeAnimModule$* { *; }

# compileOnly の libxposed API に関する警告を抑止
-dontwarn io.github.libxposed.**
