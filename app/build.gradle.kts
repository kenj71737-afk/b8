plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.dublive.live"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.dublive.live"
        minSdk = 26
        targetSdk = 34
        versionCode = 57
        versionName = "1.0.56"
    }

    signingConfigs {
        // v1.0.56 — pinned debug keystore from the v1.0.54/55 round
        // (dublive-debug.jks at repo root, standard debug credentials,
        // sideload-only, NOT a release key) so this build installs
        // over v1.0.55 keeping keys/settings. v1.0.53 had no pinned
        // key, so coming from 1.0.53 still needs one uninstall +
        // key re-entry. Absent file -> Gradle default debug signing.
        getByName("debug") {
            val pinnedDebugKeystore = rootProject.file("dublive-debug.jks")
            if (pinnedDebugKeystore.exists()) {
                storeFile = pinnedDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okio:okio:3.6.0")
    // v1.0.39 — ML Kit Text Recognition v2, CHINESE script, BUNDLED
    // variant (com.google.mlkit group): the model ships inside the
    // APK, so OCR runs on-device and offline with NO Google Play
    // services model download. (The play-services-mlkit group is the
    // UNBUNDLED thin client — it downloads the model on first use
    // and fails on a phone without Play services, e.g. a China-ROM
    // device. Do NOT swap this for the play-services artifact.)
    // ~4 MB per ABI. Used by OcrCapture for burned-in subtitles.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}
