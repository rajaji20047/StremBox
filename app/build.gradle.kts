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
        versionCode = 22
        versionName = "1.3.5"

    }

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

    // First player: LibMPV (FFmpeg + libass — AC3/EAC3/DTS/TrueHD,
    // ASS/SSA styled subs, big remuxes). Same library Nuvio Android uses.
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.2.2")

    // Second player: Media3 ExoPlayer + Jellyfin FFmpeg decoder.
    // Jellyfin ships one statically-linked libffmpegJNI.so, so it
    // cannot collide with LibMPV's libav*.so files.
    // Third player "EXN": NextLib FFmpeg renderers, vendored in
    // app/libs/nextlib-exn.aar with its FFmpeg libs renamed
    // (libavcodec.so -> libxncodec.so etc., SONAME/DT_NEEDED patched
    // in place) so they cannot collide with LibMPV either.
    // Media3 1.9.3 is NextLib's version; Jellyfin's 1.9.0 decoder
    // references were verified present in 1.9.3.
    val media3 = "1.9.3"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation(files("libs/nextlib-exn.aar"))

    // Fourth player "FS": FSPlayer (ijkplayer successor, FFmpeg
    // 8.1.2, accurate seek). Its AAR ships only libfsplayer.so +
    // libsmb2.so (FFmpeg statically linked), so no native lib name
    // collides with MPV, EXN or Jellyfin.
    implementation("io.github.debugly:fsplayer:1.1.2")
}
