plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val mpvAarOnly by configurations.creating

android {
    namespace = "com.strembox.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.strembox.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 16
        versionName = "1.2.1"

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

    sourceSets {
        getByName("main") {
            // libmpv's own libc++_shared.so, extracted below. Generated
            // jniLibs take priority over AAR dependencies, so this wins
            // over LibVLC's much older libc++ (911 KB vs libmpv's 9.4 MB).
            // With pickFirsts alone the winner depended on dependency
            // order, and libmpv failed to load against VLC's libc++.
            jniLibs.srcDir(layout.buildDirectory.dir("generated/mpvCxx"))
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += listOf(
                "**/libc++_shared.so",
                // nextlib (NEXT) and LibMPV both ship FFmpeg libs.
                "**/libavcodec.so",
                "**/libavformat.so",
                "**/libavutil.so",
                "**/libswresample.so",
                "**/libswscale.so",
            )
        }
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")

    // Primary engine: Next Player engine = Media3 + nextlib FFmpeg
    // extension decoders (AC3/EAC3/DTS/TrueHD audio, FFmpeg video
    // fallback) via NextRenderersFactory. UI stays StremBox's own.
    val media3 = "1.9.3"
    implementation("io.github.anilbeesetti:nextlib-media3ext:1.9.3-0.12.0")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-ui:$media3")

    // Fallback engine 1: LibMPV (FFmpeg + libass — AC3/EAC3/DTS/TrueHD, ASS/SSA styled subs, big remuxes)
    // Same library Nuvio Android uses; replaces dev.jdtech.mpv:libmpv,
    // which force-closed mid-playback on device.
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.2.2")
    mpvAarOnly("io.github.abdallahmehiz:mpv-android-lib-android:0.2.2@aar")

    // Fallback engine 2: LibVLC (AC3, EAC3, DTS, TrueHD, MKV, AVI, remuxes)
    implementation("org.videolan.android:libvlc-all:3.6.0")
}


val extractMpvLibcxx by tasks.registering(Copy::class) {
    val aar = mpvAarOnly.singleFile
    from(zipTree(aar)) {
        include(
            "jni/arm64-v8a/libc++_shared.so", "jni/armeabi-v7a/libc++_shared.so",
            // MPV's FFmpeg libs must win over nextlib's same-named ones:
            // nextlib's libavcodec lacks symbols libmpv needs
            // (dlopen failed: cannot locate symbol "av_default_...").
            "jni/arm64-v8a/libavcodec.so", "jni/armeabi-v7a/libavcodec.so",
            "jni/arm64-v8a/libavformat.so", "jni/armeabi-v7a/libavformat.so",
            "jni/arm64-v8a/libavutil.so", "jni/armeabi-v7a/libavutil.so",
            "jni/arm64-v8a/libswresample.so", "jni/armeabi-v7a/libswresample.so",
            "jni/arm64-v8a/libswscale.so", "jni/armeabi-v7a/libswscale.so",
        )
        eachFile { path = path.removePrefix("jni/") }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("generated/mpvCxx"))
}

tasks.named("preBuild") { dependsOn(extractMpvLibcxx) }
