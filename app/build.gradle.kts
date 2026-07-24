plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.probe.notificationprobe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.probe.notificationprobe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0-probe"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    // 1.1.x keeps compatibility with the project's Android 35 / AGP 8.7 toolchain.
    // Upgrade this together with compileSdk and AGP when Android 36 is adopted.
    implementation("ai.pipecat:small-webrtc-transport:1.1.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
