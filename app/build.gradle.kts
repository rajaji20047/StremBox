plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.strembox.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.strembox.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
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
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            // Ensures AGP keeps the NDK r27.1 libc++_shared.so extracted from libmpv-0.4.1
            // (placed in generated jniLibs, which takes priority over AAR dependencies).
            pickFirsts += listOf("**/libc++_shared.so")
        }
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("generated/mpvCxx"))
        }
    }
}

val mpvAarOnly by configurations.creating {
    isTransitive = false
}

val extractMpvLibcxx by tasks.registering(Copy::class) {
    val outDir = layout.buildDirectory.dir("generated/mpvCxx")
    from({
        zipTree(mpvAarOnly.singleFile)
    }) {
        include("jni/arm64-v8a/libc++_shared.so", "jni/armeabi-v7a/libc++_shared.so")
        eachFile { path = path.removePrefix("jni/") }
        includeEmptyDirs = false
    }
    into(outDir)
}

tasks.named("preBuild").configure {
    dependsOn(extractMpvLibcxx)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")

    // Primary engine: AndroidX Media3 ExoPlayer (MP4, MKV, WebM, HLS, DASH, RTSP)
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-ui:$media3")

    // Fallback engine 1: LibMPV (FFmpeg + libass — AC3/EAC3/DTS/TrueHD, ASS/SSA styled subs, big remuxes)
    implementation("dev.jdtech.mpv:libmpv:0.4.1")
    mpvAarOnly("dev.jdtech.mpv:libmpv:0.4.1@aar")

    // Fallback engine 2: LibVLC (AC3, EAC3, DTS, TrueHD, MKV, AVI, remuxes)
    implementation("org.videolan.android:libvlc-all:3.6.0")
}
