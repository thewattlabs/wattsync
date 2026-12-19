# KMP Android Plugin Migration — Design Document

## Status

**Implemented** — Completed 2026-12-19 in PR #25. All three phases done, CI green.

Two details below were corrected after the fact in the phase 5.4 hardening change: the target block is
`kotlin { android {} }` (AGP 9.5 deprecates `androidLibrary {}`), and `androidApp` needs no
`org.jetbrains.kotlin.android` plugin because AGP 9's built-in Kotlin compiles it. Section A.2 and B.2 show the
shipped form.

## Problem Statement

AGP 9.0+ is incompatible with the `com.android.library` and `com.android.application` plugins when used alongside
`org.jetbrains.kotlin.multiplatform`. The project currently works around this with temporary bypass flags in
`gradle.properties`:

```
android.builtInKotlin=false
android.newDsl=false
```

These flags are **deprecated** and will be **removed in AGP 10** (expected H2 2026). When that happens, the build
breaks completely. This document describes the migration path to the supported plugin model.

## Current State

### Module structure

```
core/       → kotlin("multiplatform") + com.android.library + androidTarget() + jvm()
androidApp/ → kotlin("multiplatform") + com.android.application + androidTarget() + Compose Multiplatform
```

### Key files

| File | Role |
|------|------|
| `build.gradle.kts` | Root plugin declarations (AGP 9.5.3, Kotlin 2.5.0, Compose 1.13.0) |
| `core/build.gradle.kts` | KMP library module with Android + JVM targets |
| `androidApp/build.gradle.kts` | KMP app module with Android target, Compose, native crypto tasks |
| `gradle.properties` | Contains bypass flags + `kotlin.mpp.applyDefaultHierarchyTemplate=false` |
| `settings.gradle.kts` | Includes `:core` and `:androidApp` |

### `core/` module details

- Targets: `androidTarget()`, `jvm()`
- Custom source set: `jvmSharedMain` (shared between `jvmMain` and `androidMain`)
- Dependencies: coroutines, serialization, ktor (commonMain); JSch (jvmSharedMain); ktor-cio, cryptofs, sshd-sftp (jvmTest); ktor-okhttp, documentfile (androidMain)
- Custom task: `cargoBuildCryptoCore` (builds Rust cdylib for JNI tests)
- `jvmTest` task configured with `java.library.path` for native library loading

### `androidApp/` module details

- Targets: `androidTarget()` only
- Dependencies: project(":core"), Compose runtime/foundation/material3/ui, coroutines, serialization (commonMain); activity-compose, lifecycle-viewmodel-compose, documentfile, work-runtime, ktor-okhttp (androidMain)
- Custom tasks: `cargoNdkBuildCryptoCore` (builds Rust for 4 ABIs), `verifyNativeCrypto` (fails if .so missing)
- `preBuild` depends on `verifyNativeCrypto`
- `android {}` block: namespace, compileSdk 37.1, minSdk 26, targetSdk 37, Java 17, jniLibs source dir
- Source sets: `commonMain`, `androidMain`, `androidUnitTest`

## Target State

Per the [JetBrains AGP 9 migration guide](https://kotlinlang.org/docs/multiplatform/multiplatform-project-agp-9-migration.html):

```
core/       → kotlin("multiplatform") + com.android.kotlin.multiplatform.library + kotlin { android {} }
androidApp/ → com.android.application + AGP 9 built-in Kotlin + Jetpack Compose (NO KMP plugin)
```

### Key principle

The Android **entry point** (Activity, Application, AndroidManifest) must live in a **pure Android module** that
does NOT use the KMP plugin. The **shared code** lives in a KMP library module using the new
`com.android.kotlin.multiplatform.library` plugin.

## Migration Steps

### Phase A: Migrate `core/` to `com.android.kotlin.multiplatform.library`

**Complexity: Low** — This module is already a library; the change is mostly mechanical.

#### A.1 Root `build.gradle.kts`

Add the new plugin (keep the old one until `androidApp/` is migrated):

```kotlin
plugins {
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false  // NEW
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
```

#### A.2 `core/build.gradle.kts`

**Before:**
```kotlin
plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library")
}

kotlin {
    androidTarget()
    jvm()
    // ... source sets ...
}

android {
    namespace = "wattsync.core"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig { minSdk = 26 }
    compileOptions { ... }
}
```

**After:**
```kotlin
plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")  // CHANGED
}

kotlin {
    android {  // CHANGED: replaces androidTarget(). `androidLibrary {}` is deprecated in AGP 9.5
        namespace = "wattsync.core"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 26
        withHostTest {}  // otherwise commonTest never runs against the Android target
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    jvm()
    jvmToolchain(21)
    // ... source sets stay the same ...
}

// REMOVED: the entire project-level android {} block (its config moved into kotlin { android {} })
```

#### A.3 Changes to watch for

- The project-level `android {}` block is **removed** — all config moves into `kotlin { android {} }`
- `compileOptions` (Java 17) moves into `kotlin { android { compilerOptions {} } }`
- Add `withHostTest {}`, or AGP warns that `commonTest` exists with no Android host tests and `androidMain` code has
  no host-test path
- The `jvmSharedMain` custom source set hierarchy should remain unchanged
- The `cargoBuildCryptoCore` task and `jvmTest` configuration stay unchanged
- Build variants (debug/release) are **not supported** by the new plugin — check if any exist
- `debugImplementation` becomes `androidRuntimeClasspath` if used (not currently used in `core/`)

#### A.4 Verification for Phase A

```bash
./gradlew :core:jvmTest          # JVM tests must pass
./gradlew :core:build            # Module must build
```

At this point, `androidApp/` still uses the bypass flags. Both old and new plugins coexist.

---

### Phase B: Extract `androidApp/` as a pure Android module

**Complexity: High** — This is the major architectural change.

The current `androidApp/` is a KMP module. It must become a **pure Android application module** that depends on
`core/` as a regular library dependency.

#### B.1 What moves and what stays

| Item | Action |
|------|--------|
| `MainActivity.kt` | Move to `androidApp/src/main/` |
| `AndroidManifest.xml` | Stays in `androidApp/src/main/` |
| `commonMain/` code (pair config, UI shared logic) | **Evaluate**: if truly shared, move to `core/`; if Android-only, move to `androidApp/src/main/` |
| `androidMain/` code | Move to `androidApp/src/main/` |
| Compose UI code | Move to `androidApp/src/main/` — switch from Compose Multiplatform to Jetpack Compose |
| `androidUnitTest/` | Move to `androidApp/src/test/` |
| Native crypto tasks (`cargoNdkBuildCryptoCore`, `verifyNativeCrypto`) | Move to `androidApp/build.gradle.kts` unchanged |
| `jniLibs` source dir config | Move to `androidApp/build.gradle.kts` unchanged |

#### B.2 `androidApp/build.gradle.kts` — Before and After

**Before (KMP module):**
```kotlin
plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.application")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    androidTarget()
    jvmToolchain(21)
    sourceSets {
        commonMain.dependencies { ... }
        androidMain.dependencies { ... }
    }
}

android { ... }
// ... custom tasks ...
```

**After (pure Android module):**
```kotlin
plugins {
    id("com.android.application")
    // No Kotlin plugin: AGP 9's built-in Kotlin compiles this module. Adding
    // org.jetbrains.kotlin.android fails the build.
    kotlin("plugin.serialization")
    id("org.jetbrains.compose")               // Keep: Compose Multiplatform works in Android modules
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "wattsync.app"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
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
    sourceSets.getByName("main") {
        jniLibs.srcDir(cryptoJniLibs)
    }
}

dependencies {
    implementation(project(":core"))           // CHANGED: regular dependency, not KMP source set
    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
    implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
    implementation("org.jetbrains.compose.material3:material3:1.13.0")
    implementation("org.jetbrains.compose.ui:ui:1.13.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("io.ktor:ktor-client-okhttp:3.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.5.0")
}

// ... custom tasks (cargoNdkBuildCryptoCore, verifyNativeCrypto) stay unchanged ...
```

#### B.3 Code migration

1. **Move `androidApp/src/androidMain/` → `androidApp/src/main/`**
   - Rename the directory
   - Update package declarations if needed (shouldn't be needed)

2. **Move `androidApp/src/commonMain/` code**:
   - If the code is Android-specific (Compose UI, Activity, ViewModel): move to `androidApp/src/main/`
   - If the code is genuinely cross-platform (data models, business logic): move to `core/src/commonMain/`
   - **Audit needed**: list all files in `commonMain/` and classify each one

3. **Move `androidApp/src/androidUnitTest/` → `androidApp/src/test/`**

4. **Update imports**: Code that was in `commonMain` and referenced `core/` classes via KMP source set
   dependencies may need import adjustments.

5. **Compose Multiplatform vs Jetpack Compose**:
   - The project uses `org.jetbrains.compose` (Compose Multiplatform)
   - In a pure Android module, this still works — Compose Multiplatform provides the Compose runtime for Android
   - No code changes needed for Compose itself, but verify all Compose imports resolve

#### B.4 Root `build.gradle.kts` — After Phase B

```kotlin
plugins {
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    id("com.android.application") version "9.5.3" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}

// REMOVED: id("com.android.library") — no longer needed
```

#### B.5 `gradle.properties` — After Phase B

```
kotlin.code.style=official
kotlin.mpp.applyDefaultHierarchyTemplate=false
android.useAndroidX=true
org.gradle.jvmargs=-Xmx3g

# REMOVED: android.builtInKotlin=false
# REMOVED: android.newDsl=false
```

---

### Phase C: Cleanup and verification

#### C.1 Remove obsolete configuration

- Remove `id("com.android.library")` from root `build.gradle.kts` (no module uses it anymore)
- Remove bypass flags from `gradle.properties`
- Remove `androidTarget()` references from any remaining build logic
- Update `AGENTS.md`, `docs/plan.md`, `README.md`, `CONTRIBUTING.md`

#### C.2 Full verification

```bash
# Rust crypto (unchanged, but verify)
cargo test --manifest-path crypto-core/Cargo.toml --all-features
cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings

# Kotlin/JVM tests
./gradlew :core:jvmTest

# Android build and test
./gradlew :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug

# Verify native ABI packaging
unzip -l androidApp/build/outputs/apk/debug/androidApp-debug.apk | grep "lib/.*/libwattsync_crypto.so"
# Expected: arm64-v8a, armeabi-v7a, x86, x86_64
```

#### C.3 CI validation

Push to a branch and verify all CI checks pass:
- `core` workflow: build, test, lint, assembleDebug
- `crypto-core` workflow: fmt, clippy, test, deny
- CodeQL analysis

---

## Risk Assessment

| Risk | Severity | Likelihood | Mitigation |
|------|----------|------------|------------|
| ~~`commonMain/` code has hidden Android dependencies~~ | ~~High~~ | **Resolved** | Audit complete: no `commonMain/` source exists; all code is in `androidMain/` |
| `jvmSharedMain` code (JSch) not available through AAR | **High** | Medium | Verify during Phase A that `core/` AAR includes `jvmSharedMain` classes; may need to move JSch code to `androidMain` in `core/` |
| Compose Multiplatform APIs don't resolve in pure Android module | Medium | Low | Compose MP is designed to work in Android modules; test early |
| Native crypto tasks break | Medium | Low | Tasks are self-contained Gradle code; copy unchanged |
| `project(":core")` dependency resolution changes | Medium | Medium | KMP library produces an AAR; Android module consumes it as a regular dependency; verify during Phase A |
| `expect`/`actual` declarations need resolution | **Resolved** | — | Audit complete: none exist in `androidApp/` |
| CI cache invalidation causes slow builds | Low | High | Expected; first build after migration will be slow |

## Audit Results (2026-12-19)

### `androidApp/` source tree — surprisingly simple

```
androidApp/src/
├── androidMain/
│   ├── kotlin/wattsync/app/
│   │   ├── AppViewModel.kt
│   │   ├── MainActivity.kt
│   │   ├── PairRunner.kt
│   │   ├── PairScheduler.kt
│   │   ├── PairStore.kt
│   │   ├── StoredPair.kt
│   │   └── SyncWorker.kt
│   └── res/
│       ├── drawable/
│       └── xml/
└── androidUnitTest/
    └── kotlin/wattsync/app/
        └── StoredPairTest.kt
```

### Key findings

1. **No `commonMain/` source directory exists.** All 7 Kotlin files are in `androidMain/`. The
   `commonMain.dependencies {}` block in the build file only declares dependencies — there is no actual
   `commonMain/` code.

2. **No `expect`/`actual` declarations.** No KMP-specific code patterns to resolve.

3. **All code is already Android-specific.** ViewModel, Activity, Worker, Scheduler, Store — all Android
   framework classes. Nothing needs to be classified as "shared."

### Impact on migration

Phase B is **significantly simpler** than originally estimated:

- **No code classification needed** — everything in `androidMain/` moves to `main/` as-is
- **No expect/actual resolution** — none exist
- **Directory rename only**: `androidMain/` → `main/`, `androidUnitTest/` → `test/`
- **Build file change**: merge `commonMain.dependencies {}` into the top-level `dependencies {}` block
- **Resource move**: `androidMain/res/` → `main/res/`

### Remaining open questions

1. **Does `core/` expose an AAR that `androidApp/` can consume?** — The new KMP library plugin should produce an
   AAR, but the exact consumption pattern needs verification during Phase A.

2. **Does the `jvmSharedMain` source set in `core/` cause issues with AAR consumption?** — The shared JVM/Android
   code in `jvmSharedMain` (JSch backend) needs to be available to `androidApp/` through the AAR. This is the
   main technical risk.

## Effort Estimate (revised)

| Phase | Effort | Notes |
|-------|--------|-------|
| Phase A: `core/` migration | 0.5–1 day | Mechanical changes, well-documented |
| Phase B: `androidApp/` extraction | 1–2 days | Simple directory rename + build file merge; no code classification needed |
| Phase C: Cleanup + verification | 0.5 day | Documentation, CI validation |
| **Total** | **2–3.5 days** | Revised down from 4–7 days based on audit |

## Deadline

AGP 10 is expected **H2 2026**. The bypass flags will stop working when AGP 10 is adopted. Recommend completing
this migration **before** any AGP 10 upgrade, ideally by **mid-2026** to leave buffer.

## References

- [JetBrains: Updating multiplatform projects with Android apps to use AGP 9](https://kotlinlang.org/docs/multiplatform/multiplatform-project-agp-9-migration.html)
- [Android: Set up the Android Gradle library plugin for KMP](https://developer.android.com/kotlin/multiplatform/plugin)
- [JetBrains Blog: Update your Kotlin projects for Android Gradle Plugin 9.0](https://blog.jetbrains.com/kotlin/2026/01/update-your-projects-for-agp9/)
- [Kotlin Agent Skills: AGP 9 Migration](https://github.com/Kotlin/kotlin-agent-skills/tree/main/skills/kotlin-tooling-agp9-migration)
