package wattsync.core.spi

import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import wattsync.core.test.FakeBackend

/**
 * Fails the build when a [Backend] implementation is not spoken for.
 *
 * The four data-loss bugs in the audit each broke the same rule in a different backend, and each was
 * found by reading the code. This test is the part that does not depend on somebody reading: a new
 * implementation on the JVM classpath that is absent from [BackendCoverageRegistry] stops the build,
 * so its author has to either run it against [BackendConformance] or say, in the registry, why not.
 *
 * Only public implementations count: a `private class` in a test file is a decorator the tests put
 * underneath a backend, and nothing outside its own file could select it as a pair endpoint.
 */
class BackendCoverageTest {

    @Test
    fun everyJvmBackendImplementationIsRegistered() {
        val found = backendImplementations()
        val expected = setOf(
            "wattsync.core.test.FakeBackend",
            "wattsync.core.local.NioLocalBackend",
            "wattsync.core.webdav.WebDavBackend",
            "wattsync.core.sftp.SftpBackend",
            "wattsync.core.filen.FilenBackend",
            "wattsync.core.vault.VaultBackend",
        )
        assertTrue(
            found.containsAll(expected),
            "the classpath scan missed ${expected - found}, so it cannot vouch for the rest",
        )

        assertEquals(
            emptySet(),
            BackendCoverageRegistry.uncovered(found),
            "a Backend implementation is missing from BackendCoverageRegistry: run it against " +
                "BackendConformance and register it, or register the reason it cannot be run",
        )
        assertEquals(
            emptySet(),
            BackendCoverageRegistry.stale(found),
            "BackendCoverageRegistry names an implementation that no longer exists",
        )
        assertEquals(
            emptyList(),
            BackendCoverageRegistry.unexplained(),
            "a backend that is not covered by BackendConformance has to say why",
        )
        assertEquals(
            emptyList(),
            BackendCoverageRegistry.undecidedChangeFeed(),
            "a backend either has a change feed or has to say why the engines will scan it instead",
        )
        assertEquals(
            emptyList(),
            BackendCoverageRegistry.undecidedStreaming(),
            "a backend either streams a buffer at a time or has to say why it moves whole files",
        )
    }

    @Test
    fun everyRegisteredMeasurementIsARealTestClass() {
        val loader = classLoader()
        val conformance = BackendConformance::class.java

        BackendCoverageRegistry.entries.forEach { entry ->
            when (entry.measurement) {
                BackendMeasurement.CONFORMANCE -> for (name in listOf(entry.measuredBy) + entry.alsoMeasuredBy) {
                    val measured = Class.forName(name, false, loader)
                    assertTrue(
                        conformance.isAssignableFrom(measured),
                        "$name is registered as conformance for ${entry.backend} but does not extend BackendConformance",
                    )
                    assertTrue(hasTestMethods(measured), "$name declares no test")
                }

                BackendMeasurement.CONTRACT_TESTS -> {
                    val measured = Class.forName(entry.measuredBy, false, loader)
                    assertTrue(hasTestMethods(measured), "${entry.measuredBy} declares no test")
                }

                BackendMeasurement.OTHER_PLATFORM -> Unit
            }
            if (entry.measurement != BackendMeasurement.OTHER_PLATFORM) {
                Class.forName(entry.backend, false, loader)
            }
        }

        assertEquals(
            BackendCoverageRegistry.entries.size,
            BackendCoverageRegistry.entries.map { it.backend }.toSet().size,
            "an implementation is registered twice",
        )

        val runs = BackendCoverageRegistry.measurements()
        assertEquals(
            runs.size,
            runs.toSet().size,
            "a test class is named as the measurement of more than one entry",
        )
    }

    @Test
    fun everyConformanceSubclassIsRegisteredForItsBackend() {
        val loader = classLoader()
        val conformance = BackendConformance::class.java
        val registered = BackendCoverageRegistry.entries
            .filter { it.measurement == BackendMeasurement.CONFORMANCE }
            .flatMap { listOf(it.measuredBy) + it.alsoMeasuredBy }
            .toSet()

        val subclasses = classRoots()
            .flatMap { classNamesUnder(it) }
            .mapNotNull { name -> loadOrNull(name, loader) }
            .filter { conformance.isAssignableFrom(it) && !Modifier.isAbstract(it.modifiers) }
            .map { it.name }
            .toSet()

        assertTrue(subclasses.isNotEmpty(), "no conformance subclass was found on the classpath")
        assertEquals(
            emptySet<String>(),
            subclasses - registered,
            "a BackendConformance subclass is not registered, so nothing guarantees it runs: ${subclasses - registered}",
        )
    }

    private fun classLoader(): ClassLoader =
        Thread.currentThread().contextClassLoader ?: Backend::class.java.classLoader

    private fun backendImplementations(): Set<String> {
        val loader = classLoader()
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

    private fun hasTestMethods(type: Class<*>): Boolean =
        type.methods.any { method ->
            method.annotations.any { it.annotationClass.java.name.endsWith(".Test") }
        }

    private fun classRoots(): List<File> = listOf(
        Backend::class.java.protectionDomain.codeSource.location,
        FakeBackend::class.java.protectionDomain.codeSource.location,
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
