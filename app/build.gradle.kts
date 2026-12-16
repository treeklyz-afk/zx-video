plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.zx.video"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.zx.video"
        minSdk = 24
        // IMPORTANT: targetSdk 28 keeps execution/dlopen of PyInstaller onefile
        // extracted runtime working on Android 10+ (W^X bypass for Termux-style ELF).
        targetSdk = 28
        versionCode = 1
        versionName = "3.4.2"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libzx.so"
            keepDebugSymbols += "**/libandroid-support.so"
        }
    }

    androidResources {
        noCompress += listOf("so")
    }

    lint {
        // APK is distributed directly; keep API 28 for the bundled executable runtime.
        disable += "ExpiredTargetSdkVersion"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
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
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.webkit:webkit:1.10.0")
}
