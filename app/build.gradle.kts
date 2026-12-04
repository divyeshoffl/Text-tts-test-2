plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.pagevoice"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.pagevoice.test2" // separate app ID so it installs alongside test build 1
        minSdk = 24
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"

        // Where optional voice packs are downloaded from (set by CI; see README).
        val voiceBase = System.getenv("VOICE_BASE_URL") ?: ""
        buildConfigField("String", "VOICE_BASE_URL", "\"$voiceBase\"")

    }

    // One small APK per CPU type (+ a universal one). Phones should install their own.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sideload-only build: signed with the debug key so it installs without extra setup.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        // Compress native libs inside the APK: smaller download.
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin", "kotlin-tooling-metadata.json") }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.media:media:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jsoup:jsoup:1.18.1")
    // PDF text extraction, Apache 2.0, works offline.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    // Offline text recognition (Tesseract, Apache 2.0). OpenMP build uses all CPU cores.
    implementation("cz.adaptech.tesseract4android:tesseract4android-openmp:4.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
