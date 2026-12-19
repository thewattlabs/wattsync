plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.application")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    androidTarget()
    jvmToolchain(17)

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
        }
        androidMain.dependencies {
            implementation("androidx.activity:activity-compose:1.9.3")
            implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
            implementation("androidx.documentfile:documentfile:1.0.1")
            implementation("androidx.work:work-runtime-ktx:2.10.0")
            implementation("io.ktor:ktor-client-okhttp:3.0.3")
        }
        androidUnitTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    namespace = "wattsync.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "wattsync.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main") {
        jniLibs.srcDir(rootDir.toPath().resolve("crypto-core/jniLibs").toFile())
    }
}

val androidNdkRoot = System.getenv("ANDROID_NDK_ROOT") ?: System.getenv("ANDROID_NDK_HOME")

val cargoNdkBuildCryptoCore = tasks.register<Exec>("cargoNdkBuildCryptoCore") {
    group = "build"
    description = "Builds the Rust crypto-core native libraries for Android ABIs"
    workingDir = rootDir.toPath().resolve("crypto-core").toFile()
    onlyIf("Android NDK not configured (set ANDROID_NDK_ROOT)") { androidNdkRoot != null }
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-t", "armeabi-v7a",
        "-t", "x86_64",
        "-t", "x86",
        "-o", "./jniLibs",
        "build", "--release", "--features", "jni-bindings",
    )
    environment("ANDROID_NDK_ROOT", androidNdkRoot ?: "")
}

tasks.named("preBuild") {
    dependsOn(cargoNdkBuildCryptoCore)
}
