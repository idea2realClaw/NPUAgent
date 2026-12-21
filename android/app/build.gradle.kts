plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

// Single source of truth for the app version; bump on every code change (git tag vX.Y.Z matches).
val appVersion = "0.2.11"

val hexagonSdkRoot = (project.findProperty("hexagonSdkRoot") as String?) ?: System.getenv("HEXAGON_SDK_ROOT") ?: ""
val hexagonToolsRoot = (project.findProperty("hexagonToolsRoot") as String?) ?: System.getenv("HEXAGON_TOOLS_ROOT") ?: ""

android {
    namespace = "com.idea2realSoft.NPUAgent"
    compileSdk = 36
    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "com.idea2realSoft.NPUAgent"
        minSdk = 28
        targetSdk = 35
        versionCode = 87
        versionName = appVersion
        buildConfigField("String", "APP_VERSION", "\"$appVersion\"")
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                arguments += "-DGGML_HEXAGON=ON"
                arguments += "-DPREBUILT_LIB_DIR=android_aarch64"
                arguments += "-DHEXAGON_SDK_ROOT=$hexagonSdkRoot"
                arguments += "-DHEXAGON_TOOLS_ROOT=$hexagonToolsRoot"
                val qnnIncludeRoot = (project.findProperty("qnnIncludeRoot") as String?) ?: "C:/Qualcomm/AIStack/QAIRT/2.48.40.260702/include/QNN"
                arguments += "-DQNN_INCLUDE_ROOT=$qnnIncludeRoot"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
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

    // The bundled QNN context binaries are ~157 MiB and already incompressible.
    // Keep them stored in the APK so first-run staging is a plain file copy.
    aaptOptions {
        noCompress("bin")
    }

    // Stable artifact name. Android identifies an app by applicationId + signing key,
    // never by the APK file name, so keep the output predictable for adb install.
    applicationVariants.all {
        outputs.all {
            if (this is com.android.build.gradle.internal.api.BaseVariantOutputImpl) {
                outputFileName = "LMTest.apk"
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Embedded CPython 3.13 for on-device scripts (mail tools + matplotlib charts).
// matplotlib 3.8.4 and numpy 1.26.2 ship as cp313 arm64-v8a Android wheels in
// Chaquopy's repository (API 24+). Do not pin a newer PyPI version: it has no
// Android wheel and pip will fail with "No matching distributions available".
chaquopy {
    defaultConfig {
        version = "3.13"
        buildPython("D:/.venv/Scripts/python.exe")
        pip {
            install("matplotlib")
        }
    }
}

dependencies {
    // sherpa-onnx 2.0.1 QNN-enabled Kotlin classes. Native libs (libsherpa-onnx-jni.so,
    // libonnxruntime.so + QNN HTP runtime) are in jniLibs/arm64-v8a.
    implementation(files("libs/sherpa-onnx-qnn-classes.jar"))
    implementation("androidx.core:core:1.15.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // bzip2 decompression for auto-downloaded QNN model archives (Java stdlib has no bz2).
    implementation("org.apache.commons:commons-compress:1.26.2")
}
