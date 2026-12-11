import java.util.Properties
import java.io.File

// Only the Android framework, the Kotlin stdlib, and sherpa-onnx v2.0.1 (Apache-2.0; native libs in jniLibs,
// Kotlin API in com/k2fsa/sherpa/onnx) running NVIDIA Canary 180M Flash int8 (CC-BY-4.0) from assets/canary.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.lanterna"
    compileSdk = 34
    defaultConfig {
        applicationId = "app.lanterna"
        minSdk = 28
        targetSdk = 34
        versionCode = 139
        versionName = "0.34.1"
        // The projector is 32-bit only; ship just that ABI.
        ndk { abiFilters += "armeabi-v7a" }
    }
    // Model files are read with AssetManager by the native engine; keep them uncompressed.
    androidResources { noCompress += listOf("ort", "onnx") }
    signingConfigs {
        // Signing secrets never live in this file. They come from a properties file (storeFile, storePassword,
        // keyAlias, keyPassword): $LANTERNA_SIGNING if set (the private release key, kept outside the project),
        // else app/keystore/keystore.properties (the local development key; scripts/app-build.sh creates it).
        create("project") {
            val f = System.getenv("LANTERNA_SIGNING")?.let { file(it) } ?: rootProject.file("keystore/keystore.properties")
            if (f.exists()) {
                val p = Properties().apply { f.inputStream().use { load(it) } }
                storeFile = File(p.getProperty("storeFile")).let { if (it.isAbsolute) it else f.absoluteFile.parentFile.resolve(p.getProperty("storeFile")) }
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("project")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// On-device Chinese text recognition (bundled model, works without Google Play services): used to move the cursor
// onto the chosen row in XGIMI Settings (XGIMI draws its menu without an accessibility tree).
dependencies {
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}
