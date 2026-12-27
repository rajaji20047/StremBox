import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.strembox.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.strembox.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 147
        versionName = "2.4.29"
        // TMDB key from GitHub secret, XOR-obfuscated at build
        // time so it is not a plain string in the APK (KING
        // 2026-12-22); empty in local builds.
        val tmdbRaw = System.getenv("TMDB_API_KEY") ?: ""
        val tmdbObf = if (tmdbRaw.isEmpty()) "" else Base64.getEncoder()
            .encodeToString(tmdbRaw.toByteArray().mapIndexed { i, b ->
                (b.toInt() xor (0x5A + i * 7)).toByte()
            }.toByteArray())
        buildConfigField("String", "TMDB_API_KEY_OBF", "\"" + tmdbObf + "\"")
    }
    buildFeatures { buildConfig = true }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            val ksPath = System.getenv("KEYSTORE_PATH")
            signingConfig = if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    // Predictive back progress callbacks (BackEventCompat)
    // need activity 1.8+; the transitive copy from appcompat
    // is older and failed compileReleaseKotlin (2026-12-23).
    implementation("androidx.activity:activity:1.9.3")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // CS3 plugins ship UI classes extending Material widgets
    // (Phisher's CfWebViewDialog extends
    // BottomSheetDialogFragment); without Material in the host
    // that class fails resolution at runtime.
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // The one player: MPV (Stremio's libmpv-android fork,
    // mpv 0.42.0, FFmpeg 9.0.2), vendored in
    // app/libs/libmpv.aar with original official native lib
    // names (libmpv.so, libavcodec.so, libplayer.so,
    // libc++_shared.so, etc.), exactly as shipped in the
    // official build (KING 2026-12-22). Java/JNI: dev.jdtech.mpv.
    // Its AAR metadata minCompileSdk is lowered 37 -> 36:
    // the AAR has no resources or API 37 references (classes
    // use Context only, native libs target API 24), while
    // this project and AGP 8.13 compile against SDK 36.
    // Metadata patch must be redone if this AAR is updated.
    implementation(files("libs/libmpv.aar"))

    // Second player (KING 2026-12-27): ExoPlayer (Media3
    // 1.11.1) + NextLib FFmpeg decoders. MPV stays default;
    // Exo is a Settings option. NextLib's FFmpeg libs share
    // MPV's names (libavcodec.so etc.), so the vendored AAR
    // is renamed same-length (libxvcodec.so, libxedia3ext.so)
    // with ELF DT_NEEDED/SONAME and the loadLibrary constant
    // patched -- no native-lib conflict with MPV. Upstream:
    // io.github.anilbeesetti:nextlib-media3ext:1.11.1-0.19.0
    // (arm64 + armeabi-v7a only, x86 dropped). Redo the
    // rename patch if this AAR is updated.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation(files("libs/nextlib-media3ext-x.aar"))

    // CS3 (CloudStream) runtime: users add repos/providers
    // themselves, nothing bundled (KING 2026-12-22).
    implementation(files("libs/cloudstream-runtime-api-4.8.0-3496e5f.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jsoup:jsoup:1.22.1")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    implementation("com.github.Blatzar:NiceHttp:0.4.18")
    implementation("org.conscrypt:conscrypt-android:2.7.0") // 16 KB page aligned; 2.5.2 was 4 KB only and fails to load on Android 17 16 KB devices
    implementation("me.xdrop:fuzzywuzzy:1.4.0")
    implementation("org.mozilla:rhino:1.8.1")
    implementation("com.uwetrottmann.tmdb2:tmdb-java:2.13.0")
    implementation(kotlin("reflect"))
    // The CS3 runtime AAR and plugins look these host libs up
    // by name; all must be in the host or install/load fails
    // with NoClassDefFoundError. Versions match upstream.
    implementation("io.ktor:ktor-http:3.5.0")
    implementation("io.ktor:ktor-client-android:3.5.0")
    implementation("dev.whyoleg.cryptography:cryptography-core:0.6.0")
    implementation("dev.whyoleg.cryptography:cryptography-provider-optimal:0.6.0")
    implementation("com.fleeksoft.ksoup:ksoup:0.2.6")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.26.3")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    // Built-in P2P/torrent streaming engine (experimental; remove together with TorrentEngine.kt if unwanted)
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:2.1.0-39")

    // Jetpack Compose runtime so CS3 plugin settings dialogs (ComposeView + Material3) open cleanly.
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.runtime:runtime")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
}
