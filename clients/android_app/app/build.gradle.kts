plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.smartess.widget"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.smartess.widget"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Підписуємо стандартним ключем (кешованим у CI), щоб APK встановлювався одразу без Play Console
            signingConfig = signingConfigs.getByName("debug")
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
