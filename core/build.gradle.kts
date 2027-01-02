plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android {
        namespace = "wattsync.core"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        // 28, matching the app: the floor is libmega.so's platform, not this module's own.
        minSdk = 28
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
            implementation("com.github.mwiede:jsch:2.28.10")
            // SMB2/SMB3, Apache-2.0, pure Java: the SMB backend's whole transport, and the reason its protocol
            // cannot reach SMB1 at all. Bouncy Castle is named rather than left to arrive transitively because
            // NTLM needs MD4, which Android's platform crypto does not provide: without it every SMB logon fails
            // with "no such algorithm: MD4 for provider BC", which reads like a server problem and is not one.
            implementation("com.hierynomus:smbj:0.15.0")
            implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")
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
    // The heap-ceiling test needs a JVM of its own: it proves a file larger than the heap moves through the engines, and
    // a run that shared this task's heap would prove nothing. `heapCeilingTest` below is where it runs.
    filter {
        excludeTestsMatching("wattsync.core.sync.HeapCeilingTest")
    }
}

/**
 * The memory ceiling, as a test rather than a sentence.
 *
 * Capped at 256 MiB and given a 512 MiB file, every stage that held a file would run out of memory before finishing, so
 * a green run is the epic's claim. It is a separate task because the cap is the point: sharing `jvmTest`'s heap would
 * let a buffered stage pass on a machine with room for it.
 */
val heapCeilingTest = tasks.register<Test>("heapCeilingTest") {
    group = "verification"
    description = "Copies and fully checks a 512 MiB file in a 256 MiB heap, through the engines' streams"
    val jvmTestCompilation = kotlin.targets.getByName("jvm").compilations.getByName("test")
    testClassesDirs = jvmTestCompilation.output.classesDirs
    classpath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles)
    maxHeapSize = "256m"
    filter {
        includeTestsMatching("wattsync.core.sync.HeapCeilingTest")
    }
    systemProperty("wattsync.projectRoot", rootDir.absolutePath)
    outputs.upToDateWhen { false }
}
