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
        targetSdk = 35
        versionCode = 58
        versionName = "1.8.0"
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

    kotlinOptions {
        jvmTarget = "17"
        // mpv-android-lib 0.2.2 is built with Kotlin 2.3 metadata; this
        // project compiles with Kotlin 2.0.21.
        freeCompilerArgs += "-Xskip-metadata-version-check"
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
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // First player: LibMPV (FFmpeg + libass — AC3/EAC3/DTS/TrueHD,
    // ASS/SSA styled subs, big remuxes). Same library Nuvio Android uses.
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.2.2")

    // Second player: Media3 ExoPlayer + Jellyfin FFmpeg decoder.
    // Jellyfin ships one statically-linked libffmpegJNI.so, so it
    // cannot collide with LibMPV's libav*.so files.
    // Third player "N-EXO": NextLib 1.11.1-0.19.0 FFmpeg
    // renderers, vendored in app/libs/nextlib-exn.aar with its
    // native libs renamed same-length (libavcodec.so ->
    // libxncodec.so, libavformat.so -> libxnformat.so,
    // libass.so -> libxss.so, etc.; SONAME/DT_NEEDED patched in
    // place, readelf-verified both ABIs) so they cannot collide
    // with LibMPV either. Rename must be redone on update.
    // Media3 1.11.1 is NextLib's version. Jellyfin's decoder is
    // still 1.9.0+1 (no newer release); every Media3 reference
    // in its classes was verified present in 1.11.1, so EXO
    // keeps its AC3/DTS FFmpeg audio path.
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-database:$media3")
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation(files("libs/nextlib-exn.aar"))

    // Fourth player "MPV2": Stremio's libmpv-android fork (mpv
    // 0.42.0, FFmpeg 9.0.2), vendored with every native lib
    // renamed same-length (libmpv.so -> libstv.so, libavcodec.so
    // -> libstcodec.so, libplayer.so -> libstayer.so,
    // libc++_shared.so -> libst+_shared.so, etc.) so none collide
    // with the first MPV's identically named libs. Java/JNI side
    // is dev.jdtech.mpv, distinct from is.xyz.mpv. Its AAR
    // metadata minCompileSdk is lowered 37 -> 36: the AAR has no
    // resources or API 37 references (classes use Context only,
    // native libs target API 24), while this project and AGP
    // 8.13 compile against SDK 36. Rename and metadata patch
    // must be redone if this AAR is ever updated.
    implementation(files("libs/stremio-mpv2.aar"))

    // CS3 (CloudStream) runtime: user khud repo/provider add
    // karta hai, pehle se kuch bundle nahi (KING 2026-12-22).
    implementation(files("libs/cloudstream-runtime-api-4.8.0-3496e5f.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jsoup:jsoup:1.22.1")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    implementation("com.github.Blatzar:NiceHttp:0.4.18")
    implementation("me.xdrop:fuzzywuzzy:1.4.0")
    implementation("org.mozilla:rhino:1.8.1")
    implementation("com.uwetrottmann.tmdb2:tmdb-java:2.13.0")
    implementation(kotlin("reflect"))
}
