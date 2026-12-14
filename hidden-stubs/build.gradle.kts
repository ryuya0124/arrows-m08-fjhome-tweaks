import java.util.Properties

plugins { `java-library` }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

val localProperties =
    Properties().apply {
        rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
    }
val platforms =
    file(
            requireNotNull(
                System.getenv("ANDROID_HOME") ?: localProperties.getProperty("sdk.dir")
            ) {
                "Android SDK の場所を ANDROID_HOME または sdk.dir で指定してください"
            }
        )
        .resolve("platforms")
val androidJar =
    platforms.resolve("android-37/android.jar").takeIf { it.isFile }
        ?: platforms
            .listFiles()
            .orEmpty()
            .filter {
                it.name.matches(Regex("""android-\d+(\.\d+)?""")) &&
                    it.resolve("android.jar").isFile
            }
            .maxWithOrNull(
                compareBy(
                    { it.name.substringAfter('-').substringBefore('.').toInt() },
                    { it.name.substringAfter('.', "0").toInt() },
                )
            )
            ?.resolve("android.jar")
        ?: error("Android SDK の android.jar が見つかりません")

dependencies { compileOnly(files(androidJar)) }
