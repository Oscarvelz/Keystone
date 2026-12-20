// Keystone Voice plugin: a separate app the keyboard binds to for offline
// dictation. Engine: Parakeet (NeMo transducer) via sherpa-onnx, on device.
// SPDX-License-Identifier: GPL-3.0-only
plugins {
    id("com.android.application")
    kotlin("android") version "2.2.21"
    kotlin("plugin.parcelize") version "2.2.21"
}

android {
    namespace = "com.oscarvelz.keystone.voice"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.oscarvelz.keystone.voice"
        minSdk = 23
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters.addAll(arrayOf("arm64-v8a", "armeabi-v7a"))
        }
    }

    buildFeatures {
        aidl = true
    }

    buildTypes {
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
    // sherpa-onnx publishes its Android AAR through JitPack (no Maven Central
    // artifact). The root project already declares jitpack.io for com.github.*
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.8")
}
