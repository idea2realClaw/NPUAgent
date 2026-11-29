plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Single source of truth for the app version; bump on every code change (git tag vX.Y.Z matches).
val appVersion = "0.0.11"

android {
    namespace = "com.qualcomm.localllmtest"
    compileSdk = 36
    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "com.qualcomm.localllmtest"
        minSdk = 28
        targetSdk = 35
        versionCode = 9
        versionName = appVersion
        buildConfigField("String", "APP_VERSION", "\"$appVersion\"")
        ndk { abiFilters += "arm64-v8a" }

    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = true } }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core:1.15.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.qualcomm.qti:geniex-android:0.3.19")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
