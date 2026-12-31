plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val autoVersionCode = project.findProperty("versionCode")?.toString()?.toIntOrNull() ?: 320
val autoVersionName = project.findProperty("versionName")?.toString() ?: "3.0.10"

android {
    namespace = "com.elterminali.v2"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.elterminali.v2"
        minSdk = 26
        targetSdk = 34
        versionCode = autoVersionCode
        versionName = autoVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        // İleride ana domain'e geçerken SADECE bu satırı değiştirip kaydetmen yeterli!
        buildConfigField("String", "APP_URL", "\"https://holy-forest-432e.canyarar58.workers.dev\"")
        buildConfigField("String", "UPDATE_JSON_URL", "\"https://github.com/can942/term-pro-apk/releases/download/v2-latest/version.json\"")
    }

    signingConfigs {
        create("release") {
            storeFile = file("elterminali-release.jks")
            storePassword = "ElTerminali2026!"
            keyAlias = "elterminali"
            keyPassword = "ElTerminali2026!"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("onnx", "traineddata")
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.webkit:webkit:1.11.0")

    // Google ML Kit (%100 Çevrimdışı & Ücretsiz Yerel OCR + Barkod)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    // Native C++ Tesseract OCR (Sayı / Tablo Hücrelerinde Rakam Kilidi — %100 Çevrimdışı)
    implementation("cz.adaptech.android:tesseract4android:4.7.0")

    // Microsoft ONNX Runtime Android (PaddleOCR PP-OCRv4 Derin Öğrenme Motoru — %100 Çevrimdışı)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")

    // CameraX (Hızlı El Terminali Barkod + Ekran OCR Okuyucu)
    val cameraxVersion = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
}
