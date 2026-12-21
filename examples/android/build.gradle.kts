import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The Magnus token comes from `android/local.properties` (git-ignored): `magnus.token=YOUR_TOKEN`. It reaches the
// app only as a manifest placeholder. Without it the build still works and the app runs in quiet mode.
val localProperties = Properties().also { props ->
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { props.load(it) }
}
val magnusToken: String = localProperties.getProperty("magnus.token", "").trim()

android {
    namespace = "ms.magnus.example"
    compileSdk = 35
    defaultConfig {
        applicationId = "ms.magnus.example"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        manifestPlaceholders["magnusToken"] = magnusToken
    }
    buildFeatures {
        buildConfig = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    implementation(project(":magnus"))
    // The SDK itself keeps to kotlin-stdlib 1.8; an app on a newer Kotlin brings its own.
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")
}
