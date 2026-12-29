import java.util.Properties

plugins {
    id("com.android.application")
}

// 署名設定ファイルの読み込み（環境変数またはユーザーホーム配下から取得）
val signingPropsPath =
    System.getenv("FJHOME_TWEAKS_SIGNING_PROPS")
        ?: "${System.getProperty("user.home")}/.android/keystores/arrows-m08-fjhome-tweaks-signing.properties"
val signingPropsFile = file(signingPropsPath)
val releaseSigningProps =
    Properties().apply {
        if (signingPropsFile.isFile) {
            signingPropsFile.inputStream().use { load(it) }
        }
    }

android {
    namespace = "net.ryuya_dev.fjhometweaks"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "net.ryuya_dev.fjhometweaks"
        minSdk = 35
        targetSdk = 36
        versionCode = 148
        versionName = "1.6.6"

        ndk {
            // M08 (MT6897) は 64bit arm64-v8a 専用のため不要 ABI を除外して APK を軽量化
            abiFilters += "arm64-v8a"
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("ja", "en")
    }

    signingConfigs {
        if (signingPropsFile.isFile) {
            create("release") {
                storeFile = file(releaseSigningProps.getProperty("storeFile"))
                storePassword = releaseSigningProps.getProperty("storePassword")
                keyAlias = releaseSigningProps.getProperty("keyAlias")
                keyPassword = releaseSigningProps.getProperty("keyPassword")
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            vcsInfo { include = false }
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (signingPropsFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // APK 内非圧縮 STORED 配置によりホストプロセスから 3 段ロード可能にする
            useLegacyPackaging = false
        }
        resources {
            // libxposed メタデータ (META-INF/xposed/**) 以外の不要なリソース・メタファイルを徹底除外
            excludes +=
                listOf(
                    "DebugProbesKt.bin",
                    "kotlin/**",
                    "META-INF/*.version",
                    "META-INF/androidx/**",
                    "META-INF/services/kotlinx.*",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/*.kotlin_module",
                )
        }
    }
}

tasks.withType<Test>().configureEach {
    // ライセンス本文だけを変更した場合も単体テストを再実行する。
    inputs.dir("src/main/assets/legal")
    inputs.file(rootProject.file("LICENSE"))

    // テスト専用の依存や BOM を除き、配布版で解決された成果物をカタログと照合する。
    val modules = configurations.getByName("releaseRuntimeClasspath")
        .incoming.artifacts.resolvedArtifacts.map { artifacts ->
            artifacts.map { it.id.componentIdentifier.displayName }.distinct().sorted().joinToString(",")
        }
    inputs.property("releaseRuntimeModules", modules)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-DreleaseRuntimeModules=${modules.get()}") })
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    compileOnly(project(":hidden-stubs"))
    compileOnly("io.github.libxposed:api:102.0.0")
    testImplementation("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("dev.ryuya.xposedkit:xposed-runtime-kit:0.2.2")
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("com.google.android.material:material:1.14.0")
}
