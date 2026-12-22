plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android {
        namespace = "wattsync.core"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        // 26 is the app's floor, and 29 was only ever the Proton Drive SDK's: with the SDK gone (#120) the
        // library has no reason to exclude two OS releases the app supports.
        minSdk = 26
        withHostTest {}
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    jvm()
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-opt-in=kotlin.time.ExperimentalTime")
    }

    sourceSets {
        val commonMain = getByName("commonMain")
        val jvmMain = getByName("jvmMain")
        val androidMain = getByName("androidMain")
        val jvmSharedMain = create("jvmSharedMain") {
            dependsOn(commonMain)
        }
        jvmMain.dependsOn(jvmSharedMain)
        androidMain.dependsOn(jvmSharedMain)

        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("io.ktor:ktor-client-core:3.6.3")
        }
        jvmSharedMain.dependencies {
            implementation("com.github.mwiede:jsch:2.28.9")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        jvmTest.dependencies {
            implementation("io.ktor:ktor-client-cio:3.6.3")
            // Answers Proton's requests in-process, so the header every one of them must carry can be
            // read off the request rather than off a server that records it as a side effect.
            implementation("io.ktor:ktor-client-mock:3.6.3")
            implementation("org.cryptomator:cryptofs:2.9.0")
            implementation("org.apache.sshd:sshd-sftp:2.21.0")
        }
        androidMain.dependencies {
            implementation("io.ktor:ktor-client-okhttp:3.6.3")
            implementation("androidx.documentfile:documentfile:1.1.0")
        }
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
