plugins {
    // AGP 9 compiles androidApp with the built-in Kotlin support, which uses the Kotlin Gradle
    // plugin on this classpath rather than a version of its own (its bundled KGP is lower and
    // only a minimum). This pin therefore decides the app's compiler too: treat a change to it as
    // a Kotlin upgrade, and never let AGP's bundled version win.
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    id("com.android.application") version "9.5.3" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
