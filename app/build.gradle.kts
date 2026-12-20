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
        versionCode = 17
        versionName = "1.3.0"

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
    implementation("androidx.webkit:webkit:1.12.1")

    // First-priority player: LibMPV (FFmpeg + libass — AC3/EAC3/DTS/TrueHD,
    // ASS/SSA styled subs, big remuxes). Same library Nuvio Android uses.
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.2.2")

    // Second/fallback player: IJKPlayer 0.8.8 (bilibili, FFmpeg n3.4).
    // Official artifacts were only on jcenter (dead) and are not on
    // Maven Central, so the three AARs are vendored in app/libs
    // (hash-verified identical across two jcenter mirrors). Its native
    // libs are libijkffmpeg/libijkplayer/libijksdl — no name clash with
    // MPV's libav* set, so both engines coexist in one APK.
    implementation(files("libs/ijkplayer-java.aar"))
    implementation(files("libs/ijkplayer-arm64.aar"))
    implementation(files("libs/ijkplayer-armv7a.aar"))
}
