plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()

android {
    namespace = "com.smartess.widget"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.smartess.widget"
        minSdk = 26
        targetSdk = 34
        // Автоматично збільшує versionCode при кожній збірці в GitHub Actions для оновлення APK поверх старого
        versionCode = if (ciRunNumber != null) (100 + ciRunNumber) else 100
        versionName = if (ciRunNumber != null) "1.6.$ciRunNumber" else "1.6.0"
    }

    signingConfigs {
        create("release") {
            val customKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
            storeFile = if (!customKeystorePath.isNullOrBlank()) {
                file(customKeystorePath)
            } else {
                file("keystore/smartess-release.p12")
            }
            storeType = "PKCS12"
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "smartess2026"
            keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "smartess_release"
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "smartess2026"
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
    // Використовуємо виключно нативний Android SDK + стандартну бібліотеку Kotlin (мінімальний розмір APK ~1.5 МБ)
}
