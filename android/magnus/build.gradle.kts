import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val repoRoot: File = rootDir.parentFile

android {
    namespace = "ms.magnus.sdk"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }
    buildFeatures {
        androidResources = false
        buildConfig = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = false
        unitTests.all {
            it.systemProperty("robolectric.conscryptMode", "OFF")
            it.systemProperty("magnus.vectors", File(repoRoot, "test-vectors").absolutePath)
            it.systemProperty("magnus.repoRoot", repoRoot.absolutePath)
        }
    }
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
        apiVersion.set(KotlinVersion.KOTLIN_1_8)
        languageVersion.set(KotlinVersion.KOTLIN_1_8)
        // No-crash rule, for Java callers: Java can pass null for a non-null Kotlin parameter, and without this flag
        // the compiler-generated entry check throws into the app before the facade's own guard (a warning and a
        // no-op) runs. Kotlin callers are not covered by it: their compiler null-checks platform-typed values
        // (e.g. `Adjust.getAdid()`) at the call site, so the README tells them to check before calling.
        freeCompilerArgs.add("-Xno-param-assertions")
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.8.22")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
}
