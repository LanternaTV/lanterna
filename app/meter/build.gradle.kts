import java.util.Properties
import java.io.File

// Lanterna Meter: a phone app that measures the projector's picture with the phone camera (manual exposure,
// linear output, bracketed exposures) and drives Lanterna's measurement steps over the home network.
// Only the Android framework and the Kotlin stdlib.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.lanterna.meter"
    compileSdk = 34
    defaultConfig {
        applicationId = "app.lanterna.meter"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
    }
    signingConfigs {
        // Same signing setup as the projector app (see ../helper/build.gradle.kts).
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
