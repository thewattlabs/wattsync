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

/**
 * The official MEGA C++ SDK (BSD-2-Clause), built from a pinned commit.
 *
 * The pin is not decoration: the SDK's interface and its cryptographic model are still moving, so an
 * update has to be a deliberate commit with a green build, never a floating branch.
 *
 * Only the ABIs named here are built — each one costs a full C++ build of the SDK and its static
 * dependencies, so adding an ABI is a decision about CI time, not a list to fill in. `MEGA_NDK_ROOT`
 * overrides the NDK used for this build.
 *
 * There is no opt-out. The adapter in `androidApp` is written against the bindings this task
 * produces, so a build without them does not compile: a flag that produced an uncompilable module
 * would be a trap rather than an option.
 */
val megaSdkCommit = "6b382d59be1034037ff7db03b0f3b75633af1c05"
val megaAbis = listOf("arm64-v8a", "x86_64")
val megaWorkDir = layout.buildDirectory.dir("mega").get().asFile
val megaNdkRoot: String = providers.environmentVariable("MEGA_NDK_ROOT")
    .orElse(providers.environmentVariable("ANDROID_NDK_ROOT"))
    .orElse(providers.environmentVariable("ANDROID_NDK_HOME"))
    .getOrElse("")
val vcpkgRoot: String = providers.environmentVariable("VCPKG_ROOT").getOrElse("")

val buildMegaSdk = tasks.register<Exec>("buildMegaSdk") {
    group = "build"
    description = "Builds the official MEGA C++ SDK for the shipped Android ABIs"
    inputs.property("megaSdkCommit", megaSdkCommit)
    inputs.property("megaAbis", megaAbis.joinToString(","))
    inputs.file(rootProject.file("scripts/build-mega-sdk.sh"))
    outputs.dir(megaWorkDir.resolve("jniLibs"))
    outputs.dir(megaWorkDir.resolve("java"))
    doFirst {
        check(megaNdkRoot.isNotBlank()) {
            "Android NDK not found for the MEGA SDK build. Set MEGA_NDK_ROOT (or ANDROID_NDK_ROOT); " +
                "the app cannot be built without the MEGA bindings."
        }
        check(vcpkgRoot.isNotBlank()) {
            "VCPKG_ROOT is not set; the MEGA SDK resolves its dependencies through vcpkg."
        }
    }
    environment("MEGA_WORK_DIR", megaWorkDir.absolutePath)
    environment("MEGA_NDK_ROOT", megaNdkRoot)
    environment("MEGA_ABIS", megaAbis.joinToString(" "))
    environment("MEGA_SDK_COMMIT", megaSdkCommit)
    environment("VCPKG_ROOT", vcpkgRoot)
    commandLine("bash", rootProject.file("scripts/build-mega-sdk.sh").absolutePath)
}

/**
 * The commit this build came from, for `x-pm-appversion`.
 *
 * Proton can block a version that ships a serious bug, so the value has to identify the build it actually
 * is: a hand-written constant, or one that runs ahead of the tree, is a lie support cannot use. Read at
 * configuration time from git, which is present in every build that produces an APK.
 */
val gitCommitShort: String = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
    workingDir(rootDir)
}.standardOutput.asText.get().trim().ifEmpty { "unknown" }

android {
    namespace = "wattsync.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "wattsync.app"
        // 28 is the highest floor anything we ship actually needs: libmega.so is compiled with
        // -DANDROID_PLATFORM=28 (scripts/build-mega-sdk.sh), and claiming 26 would promise two OS
        // releases the MEGA library was never built or exercised for. The Proton Drive SDK's 29 is
        // gone with the SDK (#120); nothing else in the build has a floor above ours.
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        // The commit `ProtonIdentity` sends as the build suffix; see the `gitCommitShort` above.
        buildConfigField("String", "GIT_COMMIT_SHORT", "\"$gitCommitShort\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        checkDependencies = true
    }

    sourceSets.getByName("main") {
        jniLibs.srcDir(cryptoJniLibs)
        assets.srcDir(layout.buildDirectory.dir("generated/notices").get().asFile)
        jniLibs.srcDir(megaWorkDir.resolve("jniLibs"))
        java.srcDir(megaWorkDir.resolve("java"))
        // The listener interfaces the adapter implements are hand-written Kotlin in the SDK tree,
        // and built-in Kotlin only reads .kt from the kotlin source set, never from java.srcDir.
        kotlin.directories += megaWorkDir.resolve("java").absolutePath
    }
}

val verifyMegaSdk = tasks.register("verifyMegaSdk") {
    group = "verification"
    description = "Checks libmega.so and the SWIG bindings were produced for every shipped ABI"
    dependsOn(buildMegaSdk)
    doLast {
        val missing = megaAbis.filterNot { abi ->
            File(megaWorkDir.resolve("jniLibs"), "$abi/libmega.so").isFile
        }
        check(missing.isEmpty()) { "libmega.so missing for $missing; the APK would ship without MEGA" }
        val swig = File(megaWorkDir.resolve("java"), "nz/mega/sdk")
        val required = listOf(
            "MegaApiJava.java",
            "MegaError.java",
            "MegaGlobalListenerInterface.kt",
            "MegaListenerInterface.kt",
            "MegaLoggerInterface.kt",
            "MegaNode.java",
            "MegaRequest.java",
            "MegaRequestListenerInterface.kt",
            "MegaTransfer.java",
            "MegaTransferListenerInterface.kt",
        )
        val absent = required.filterNot { File(swig, it).isFile }
        check(absent.isEmpty()) { "the SWIG bindings in $swig are missing $absent" }
    }
}

/**
 * The third-party notices, copied out of the repository root rather than checked in twice.
 *
 * `NOTICE` is the file the licences require to be redistributed, and the About screen reads it from the APK's assets.
 * A second copy under `src/main/assets` would be a second thing to keep true, which is exactly how a notice goes stale.
 */
val syncNotices = tasks.register<Copy>("syncNotices") {
    group = "build"
    description = "Copies the repository NOTICE into the APK assets for the About screen"
    from(rootProject.file("NOTICE"))
    into(layout.buildDirectory.dir("generated/notices"))
}

tasks.named("preBuild") { dependsOn(verifyMegaSdk, syncNotices) }

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.compose.runtime:runtime:$composeVersion")
    // The one duration and two curves of DESIGN.md §3.5 land on animation-core's primitives, so the module that owns
    // them is named here rather than relied on through foundation.
    implementation("org.jetbrains.compose.animation:animation-core:$composeVersion")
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
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.13.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.13.0")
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
