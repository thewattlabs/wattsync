plugins {
    id("com.android.application")
    kotlin("plugin.serialization")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-opt-in=kotlin.time.ExperimentalTime")
    }
}

val androidAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
val composeVersion = "1.13.0"
val cryptoJniLibs = rootDir.toPath().resolve("crypto-core/jniLibs").toFile()

android {
    namespace = "wattsync.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "wattsync.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkDependencies = true
    }

    sourceSets.getByName("main") {
        jniLibs.srcDir(cryptoJniLibs)
    }
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.compose.runtime:runtime:$composeVersion")
    implementation("org.jetbrains.compose.foundation:foundation:$composeVersion")
    implementation("org.jetbrains.compose.material3:material3:$composeVersion")
    implementation("org.jetbrains.compose.ui:ui:$composeVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("io.ktor:ktor-client-okhttp:3.6.3")
    // kotlin("test-junit") is unavailable here: AGP's built-in Kotlin provides no `kotlin`
    // dependency helper, so the version has to be written out and kept equal to the root pin.
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.5.0")
}

val skipNativeCrypto = providers.gradleProperty("skipNativeCrypto")
    .map { it.toBoolean() }
    .orElse(false)

/** The NDK is required: an APK without the native library builds fine but crashes at runtime. */
val androidNdkRoot: String = run {
    val fromEnv = System.getenv("ANDROID_NDK_ROOT") ?: System.getenv("ANDROID_NDK_HOME")
    if (!fromEnv.isNullOrBlank()) return@run fromEnv
    val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    sdk?.let { File(it, "ndk").listFiles() }
        ?.filter { it.isDirectory }
        ?.maxByOrNull { it.name }
        ?.absolutePath
        ?: ""
}

val cargoNdkBuildCryptoCore = tasks.register<Exec>("cargoNdkBuildCryptoCore") {
    group = "build"
    description = "Builds the Rust crypto-core native libraries for all Android ABIs"
    workingDir = rootDir.toPath().resolve("crypto-core").toFile()
    onlyIf { !skipNativeCrypto.get() }
    doFirst {
        check(androidNdkRoot.isNotBlank() && File(androidNdkRoot).isDirectory) {
            "Android NDK not found. Install it (sdkmanager 'ndk;28.2.13676358'), set ANDROID_NDK_ROOT, " +
                "or build with -PskipNativeCrypto=true for an explicit no-crypto build."
        }
    }
    commandLine(
        listOf("cargo", "ndk") +
            androidAbis.flatMap { listOf("-t", it) } +
            listOf("-o", "./jniLibs", "build", "--release", "--features", "jni-bindings"),
    )
    environment("ANDROID_NDK_ROOT", androidNdkRoot)
}

val verifyNativeCrypto = tasks.register("verifyNativeCrypto") {
    group = "verification"
    description = "Fails the build when the packaged APK would be missing the crypto library"
    dependsOn(cargoNdkBuildCryptoCore)
    doLast {
        if (skipNativeCrypto.get()) {
            logger.warn("skipNativeCrypto=true: the APK will not contain libwattsync_crypto.so")
            return@doLast
        }
        val missing = androidAbis.filterNot { abi ->
            val so = File(cryptoJniLibs, "$abi/libwattsync_crypto.so")
            so.isFile && so.length() > 0
        }
        check(missing.isEmpty()) {
            "missing libwattsync_crypto.so for ${missing.joinToString(", ")}; " +
                "vault and filen support would crash at runtime"
        }
    }
}

tasks.named("preBuild") {
    dependsOn(verifyNativeCrypto)
}
