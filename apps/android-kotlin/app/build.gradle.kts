plugins {
    // AGP 9.x ships built-in Kotlin support: applying
    // org.jetbrains.kotlin.android again fails at configuration time with
    // "Cannot add extension with name 'kotlin'" (duplicate registration).
    id("com.android.application")
}

android {
    namespace = "com.visionxr"
    compileSdk = 36
    // Pin the NDK AGP would otherwise auto-download mid-build (that
    // download flaked in CI once); CI installs this exact version.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.visionxr"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "2.0.0"

        // Native C++ CV core (../../../native/cv-cpp) via CMake/NDK.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Unsigned release builds refuse to install; with no signingConfig
            // Gradle falls back to the debug key, which installs fine on your
            // own phone (and is the standard "run on my device" setup).
            // For the Play Store, add your own signingConfig here.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // ARCore (pose provider). Optional at runtime — see manifest meta-data.
    implementation("com.google.ar:core:1.42.0")
    // Mozilla GeckoView (primary browser engine, MPL-2.0): pinned release
    // channel build from maven.mozilla.org. 145.x is the newest line whose
    // kotlin-stdlib (2.2.20) stays compatible with this project's Kotlin
    // 2.2.10 compiler — 150+ pulls stdlib 2.3/2.4 and fails compilation
    // ("compiled with an incompatible version of Kotlin"). See README.
    implementation("org.mozilla.geckoview:geckoview:145.0.20251124145406")
    // Serves the embedded TS spatial UI from assets/ on a secure origin.
    implementation("androidx.webkit:webkit:1.12.1")
    // MediaPipe Tasks Vision hand landmarker (same 0.10.14 generation as web).
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    // Deliberately no AndroidX/CameraX: camera is framework Camera2.
}
