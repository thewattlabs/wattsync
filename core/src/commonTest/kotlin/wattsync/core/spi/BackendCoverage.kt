package wattsync.core.spi

/**
 * How one [Backend] implementation is measured against the contract on [Backend].
 *
 * The point of the registry is that the decision has to be written down. A new backend that nobody
 * measured fails the build (`BackendCoverageTest`) instead of shipping with whichever part of the
 * contract its author happened to read, which is how the four data-loss bugs in the audit were
 * found: by reading, not by a test.
 */
enum class BackendMeasurement {
    /** The implementation runs against [BackendConformance], the suite that pins the contract. */
    CONFORMANCE,

    /** No conformance subclass yet; the named test suite covers the contract for it instead. */
    CONTRACT_TESTS,

    /** The implementation cannot run on the JVM (for example an Android-only one); see [BackendCoverage.reason]. */
    OTHER_PLATFORM,
}

data class BackendCoverage(
    val backend: String,
    val measuredBy: String,
    val measurement: BackendMeasurement,
    val reason: String? = null,
)

/**
 * Every [Backend] implementation in the project and what measures it.
 *
 * `BackendCoverageTest` reflects over the implementations on the JVM classpath and fails when one is
 * missing here, so adding a backend without a decision is a build failure.
 */
object BackendCoverageRegistry {

    val entries: List<BackendCoverage> = listOf(
        BackendCoverage(
            backend = "wattsync.core.test.FakeBackend",
            measuredBy = "wattsync.core.test.FakeBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
        ),
        BackendCoverage(
            backend = "wattsync.core.local.NioLocalBackend",
            measuredBy = "wattsync.core.local.NioLocalBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
        ),
        BackendCoverage(
            backend = "wattsync.core.webdav.WebDavBackend",
            measuredBy = "wattsync.core.webdav.WebDavBackendTest",
            measurement = BackendMeasurement.CONTRACT_TESTS,
            reason = "a conformance subclass needs the mock DAV server and a denied-listing case; " +
                "tracked as the follow-up to this registry",
        ),
        BackendCoverage(
            backend = "wattsync.core.sftp.SftpBackend",
            measuredBy = "wattsync.core.sftp.SftpBackendTest",
            measurement = BackendMeasurement.CONTRACT_TESTS,
            reason = "a conformance subclass needs the in-process sshd fixture and a denied-listing case; " +
                "tracked as the follow-up to this registry",
        ),
        BackendCoverage(
            backend = "wattsync.core.filen.FilenBackend",
            measuredBy = "wattsync.core.filen.FilenBackendTest",
            measurement = BackendMeasurement.CONTRACT_TESTS,
            reason = "a conformance subclass needs the mock filen server and the native crypto library; " +
                "tracked as the follow-up to this registry",
        ),
        BackendCoverage(
            backend = "wattsync.core.vault.VaultBackend",
            measuredBy = "wattsync.core.vault.VaultBackendTest",
            measurement = BackendMeasurement.CONTRACT_TESTS,
            reason = "a conformance subclass needs a created vault and the native crypto library; " +
                "tracked as the follow-up to this registry",
        ),
        BackendCoverage(
            backend = "wattsync.core.local.SafLocalBackend",
            measuredBy = "",
            measurement = BackendMeasurement.OTHER_PLATFORM,
            reason = "SAF only exists on Android, so no JVM test can load it, and the Android unit tests " +
                "do not cover it yet: an open gap, recorded rather than passed",
        ),
    )

    /** Implementations found on the classpath that nobody has decided about. */
    fun uncovered(found: Set<String>, registry: List<BackendCoverage> = entries): Set<String> =
        found - registry.map { it.backend }.toSet()

    /**
     * Registry entries that name an implementation which no longer exists.
     *
     * `OTHER_PLATFORM` entries are left out: their class is not on the JVM classpath by definition,
     * so [known] could never contain it.
     */
    fun stale(known: Set<String>, registry: List<BackendCoverage> = entries): Set<String> =
        registry.filter { it.measurement != BackendMeasurement.OTHER_PLATFORM }
            .map { it.backend }
            .toSet() - known

    /** Entries whose measurement has to be explained, and do not explain it. */
    fun unexplained(registry: List<BackendCoverage> = entries): List<BackendCoverage> =
        registry.filter { it.measurement != BackendMeasurement.CONFORMANCE && it.reason.isNullOrBlank() }
}
