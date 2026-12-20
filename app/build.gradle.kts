import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    // Kotlin built-in AGP 9. Jangan tambahkan org.jetbrains.kotlin.android,
    // plugin itu bentrok dengan built-in Kotlin dan membuat sync gagal.
}

val signingPropsFile = file((System.getenv("HOME") ?: System.getProperty("user.home")) + "/.aether-lens-pro-signing.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.exists()) signingPropsFile.inputStream().use { load(it) }
}

android {
    namespace = "com.leunami.aetherlens"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.leunami.aetherlenspro"
        minSdk = 26
        targetSdk = 36
        versionCode = 30
        versionName = "1.3.26"
    }

    signingConfigs {
        create("release") {
            if (signingPropsFile.exists()) {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // Minify off: avoids R8 risk to the Rust JNI fallback path.
            isMinifyEnabled = false
            if (signingPropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    // .so Rust (libaether_core.so) ditaruh di src/main/jniLibs/<abi>/.
    // Tanpa .so aplikasi tetap jalan lewat fallback Kotlin di RustCore.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    testImplementation("junit:junit:4.13.2")
}
