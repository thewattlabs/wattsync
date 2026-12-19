plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library")
}

kotlin {
    androidTarget()
    jvm()
    jvmToolchain(17)

    sourceSets {
        val commonMain by getting
        val jvmMain by getting
        val androidMain by getting
        val jvmSharedMain by creating {
            dependsOn(commonMain)
        }
        jvmMain.dependsOn(jvmSharedMain)
        androidMain.dependsOn(jvmSharedMain)

        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
            implementation("io.ktor:ktor-client-core:3.0.3")
        }
        jvmSharedMain.dependencies {
            implementation("com.github.mwiede:jsch:0.2.26")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
        }
        jvmTest.dependencies {
            implementation("io.ktor:ktor-client-cio:3.0.3")
            implementation("org.cryptomator:cryptofs:2.6.0")
            implementation("org.apache.sshd:sshd-sftp:2.14.0")
        }
        androidMain.dependencies {
            implementation("io.ktor:ktor-client-okhttp:3.0.3")
            implementation("androidx.documentfile:documentfile:1.0.1")
        }
    }
}

android {
    namespace = "wattsync.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val cargoBuildCryptoCore = tasks.register<Exec>("cargoBuildCryptoCore") {
    group = "build"
    description = "Builds the Rust crypto-core cdylib for JNI tests"
    workingDir = rootDir.toPath().resolve("crypto-core").toFile()
    commandLine("cargo", "build", "--features", "jni-bindings")
}

tasks.named<Test>("jvmTest") {
    dependsOn(cargoBuildCryptoCore)
    systemProperty(
        "java.library.path",
        rootDir.toPath().resolve("crypto-core/target/debug").toString(),
    )
    systemProperty("wattsync.projectRoot", rootDir.absolutePath)
}
