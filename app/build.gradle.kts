import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

// Optional release signing: create keystore.properties in the repo root with
// storeFile/storePassword/keyAlias/keyPassword (kept out of git).
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) FileInputStream(keystorePropsFile).use { load(it) }
}

// Host Python used by Chaquopy at build time: Gradle property chaquopy.buildPython,
// then environment variable CHAQUOPY_BUILD_PYTHON, then python3.13 on PATH.
val chaquopyBuildPython: String = (findProperty("chaquopy.buildPython") as String?)
    ?: System.getenv("CHAQUOPY_BUILD_PYTHON")
    ?: "python3.13"

android {
    namespace = "run.freefall.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "run.freefall.android"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
        ndk {
            // Real phones are arm64; x86_64 keeps emulator builds working.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePropsFile.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }
    buildFeatures {
        aidl = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        buildPython(chaquopyBuildPython)
        pip {
            install("pillow==11.0.0")
            install("websockets==15.0.1")
            install("httpx==0.29.0")
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Optional privileged shell (input / uiautomator) when Shizuku is running.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Offline wake word (Vosk small Chinese model downloaded on first use).
    implementation("com.alphacephei:vosk-android:0.3.75")
    // On-device OCR fallback for apps that hide their accessibility tree (WeChat).
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
