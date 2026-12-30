plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "net.sletov.tunevoicelistener"
    compileSdk = 34

    defaultConfig {
        applicationId = "net.sletov.tunevoicelistener"
        minSdk = 24
        targetSdk = 31
        versionCode = 1
        versionName = "1.0"
        // Только реальные ABI телефонов; x86/x86_64 — эмуляторы, а .so ORT
        // по ~25-43 МБ на ABI раздувают APK вдвое.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Offline inference (ONNX Runtime for Android, CPU)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
