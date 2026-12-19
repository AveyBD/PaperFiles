plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.dhiye.paperfiles"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dhiye.paperfiles"
        // Android 8.0: covers older Boox, Meebook, Bigme and other e-ink devices.
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    // Ship only the languages we actually translate (keeps the APK small).
    androidResources {
        localeFilters += listOf("en", "bn")
        generateLocaleConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
    }

    dependenciesInfo {
        // F-Droid friendly: no proprietary blob in the APK signing block.
        includeInApk = false
        includeInBundle = false
    }
}

// Deliberately no dependencies: no AndroidX, no AppCompat, no RecyclerView.
// The platform framework is enough and keeps the app tiny and fast on slow CPUs.
