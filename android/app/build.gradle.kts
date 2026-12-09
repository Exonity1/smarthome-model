plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "de.smarthome.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.smarthome.app"
        minSdk = 31          // Android 12
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        ndk {
            // arm64-v8a: echte Handys, x86_64: Emulator (fuer das lokale KI-Modell)
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        // Native Bibliothek fuer 16-KB-Speicherseiten bauen (neuere Android-Geraete),
        // sonst warnt Android beim Start mit "nicht mit 16 KB kompatibel"
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
    }

    // llama.cpp + JNI-Bridge fuer den KI-Assistenten (aus dem smai-Prototyp)
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        // .so-Dateien unkomprimiert und 16-KB-ausgerichtet ins APK legen
        jniLibs { useLegacyPackaging = false }
    }

    androidResources {
        // Modell unkomprimiert im APK lassen, damit es direkt gemappt werden kann
        noCompress += "gguf"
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
        compose = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    // Compose bringt libandroidx.graphics.path.so mit; 1.0.1 ist fuer 16-KB-Seiten gebaut
    implementation("androidx.graphics:graphics-path:1.0.1")
}
