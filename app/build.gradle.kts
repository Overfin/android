import java.util.Properties

plugins {
    id("com.android.application")
}

// Releases are signed with the maintainer's key, kept outside the repository:
// a properties file (storeFile, password, alias) named by the
// overfin.signing property, else ~/.config/overfin-android/release.properties.
// Without it, release builds are left unsigned; debug builds are unchanged.
val signing = Properties().apply {
    val file = file((findProperty("overfin.signing") as String?)
        ?: "${System.getProperty("user.home")}/.config/overfin-android/release.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

android {
    namespace = "io.github.overfin.android"
    compileSdk = 37
    defaultConfig {
        applicationId = "org.overfin.android"
        minSdk = 24
        targetSdk = 37
        versionCode = 15
        versionName = "0.10.1"
        // ARM phones only: FFmpeg's decoders are built for these two.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        if (signing.containsKey("storeFile")) {
            create("release") {
                storeFile = file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("password")
                keyAlias = signing.getProperty("alias")
                keyPassword = signing.getProperty("password")
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
        }
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    // Downloads (Downloads.kt): Media3's store and download manager, and its
    // subtitle parsers for the stored copies' player.
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-extractor:1.11.1")
    // FFmpeg's audio decoders for what phones don't decode (DTS, TrueHD,
    // MP2; AC3 and E-AC3 where a phone lacks Dolby's): Media3's FFmpeg
    // module, built here by tools/build-ffmpeg.sh.
    implementation(files("libs/media3-decoder-ffmpeg-1.11.1.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
