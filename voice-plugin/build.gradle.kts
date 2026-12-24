// Keystone Voice plugin: a separate app the keyboard binds to for offline
// dictation. Engine: Parakeet (NeMo transducer) via sherpa-onnx, on device.
// SPDX-License-Identifier: GPL-3.0-only
plugins {
    // No versions here: AGP and the Kotlin plugins already ride on the root
    // buildscript classpath (same pattern as the :app module). Asking for a
    // version again fails the build ("already on the classpath").
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.parcelize")
}

android {
    namespace = "com.oscarvelz.keystone.voice"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.oscarvelz.keystone.voice"
        minSdk = 23
        targetSdk = 35
        // Same rule as the keyboard: bump on every shipped wave so the
        // phone can prove the update is newer than the installed one.
        versionCode = 10
        versionName = "0.5.4"
        ndk {
            abiFilters.addAll(arrayOf("arm64-v8a", "armeabi-v7a"))
        }
    }

    buildFeatures {
        aidl = true
    }

    signingConfigs {
        // Same fixed debug key as the keyboard (see app/build.gradle.kts):
        // every CI build must install over the previous one.
        getByName("debug") {
            storeFile = rootProject.file("keystore/keystone-debug.p12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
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
    // sherpa-onnx publishes its Android AAR through JitPack (no Maven Central
    // artifact). The root project already declares jitpack.io for com.github.*
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.8")
}
