package wattsync.app

import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import wattsync.core.local.SafLocalBackend
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendCoverageRegistry

/**
 * The Android half of the coverage check.
 *
 * `SafLocalBackend` cannot be loaded by a JVM test at all, so `BackendCoverageTest` in `:core` can
 * never see it — which used to mean an Android-only backend could be added without anybody deciding
 * how it is measured. This test reflects over the classpath the app actually runs on, and fails when
 * an implementation is missing from the registry.
 *
 * It does not run `BackendConformance` against SAF: that needs a fake `ContentResolver` and
 * `DocumentFile` tree, and the registry says so in the entry's reason instead of implying coverage
 * that does not exist.
 */
class AndroidBackendCoverageTest {

    @Test
    fun everyAndroidBackendImplementationIsRegistered() {
        val found = backendImplementations()

        assertTrue(
            found.contains("wattsync.core.local.SafLocalBackend"),
            "the classpath scan did not even find the Android-only backend, so it proves nothing",
        )
        assertEquals(
            emptySet(),
            BackendCoverageRegistry.uncovered(found),
            "a Backend implementation that only Android can load is missing from the registry: " +
                "register how it is measured, or why it is not",
        )
    }

    private fun backendImplementations(): Set<String> {
        val loader = Thread.currentThread().contextClassLoader ?: Backend::class.java.classLoader
        val backend = Backend::class.java
        return classRoots()
            .flatMap { classNamesUnder(it) }
            .mapNotNull { name -> loadOrNull(name, loader) }
            .filter { backend.isAssignableFrom(it) }
            .filter { Modifier.isPublic(it.modifiers) }
            .filterNot { it.isInterface || Modifier.isAbstract(it.modifiers) }
            .filterNot { it.isAnonymousClass || it.isLocalClass || it.isSynthetic }
            .map { it.name }
            .toSet()
    }

    private fun loadOrNull(name: String, loader: ClassLoader): Class<*>? =
        try {
            Class.forName(name, false, loader)
        } catch (_: Throwable) {
            null
        }

    private fun classRoots(): List<File> = listOf(
        SafLocalBackend::class.java.protectionDomain.codeSource.location,
        AppServices::class.java.protectionDomain.codeSource.location,
    )
        .map { File(it.toURI()) }
        .distinct()
        .filter { it.isDirectory }

    private fun classNamesUnder(root: File): List<String> =
        root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".class") && it.name != "module-info.class" }
            .map { file ->
                file.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
            }
            .toList()
}
