package wattsync.core.spi

/**
 * How one [Backend] implementation is measured against the contract on [Backend].
 *
 * The point of the registry is that the decision has to be written down. A new backend that nobody
 * measured fails the build instead of shipping with whichever part of the contract its author
 * happened to read, which is how the four data-loss bugs in the audit were found: by reading, not by
 * a test.
 */
enum class BackendMeasurement {
    /** The implementation runs against [BackendConformance], the suite that pins the contract. */
    CONFORMANCE,

    /** No conformance subclass yet; the named test suite covers the contract for it instead. */
    CONTRACT_TESTS,

    /**
     * The implementation cannot run on the platform the check belongs to (an Android-only backend in
     * the JVM suite, for example); [BackendCoverage.reason] has to say what is missing instead.
     */
    OTHER_PLATFORM,
}

/**
 * What a backend's [ChangeFeed] situation is.
 *
 * The engines fall back to a full scan when there is no feed, so "no feed" is a decision with a cost, and
 * this is where the cost is written down. A backend that has one names it; a backend that has none says
 * why, and the reason may not be blank — the point of the registry is that somebody had to look.
 */
sealed interface ChangeFeedCoverage {

    /** The backend answers [ChangeFeed]; [feed] names the implementation the engines will drive. */
    data class Has(val feed: String) : ChangeFeedCoverage

    /** The backend has no feed, and this is why the engines will scan it instead. */
    data class None(val reason: String) : ChangeFeedCoverage
}

/**
 * What a backend's [ContentWitness] situation is.
 *
 * The same contract as [ChangeFeedCoverage], for the same reason: a witness decides whether an integrity check can
 * be cheap or has to read the file, so "this provider declares a digest" and "this provider declares nothing" are
 * both decisions somebody made, and the second one has to say why. `VerifyNote` in the app reads this to decide
 * which depths a pair may offer, so a blank reason is a missing depth rather than a cosmetic gap.
 */
sealed interface ContentWitnessCoverage {

    /** The backend answers a witness; [kind] is what it declares and [contentDerived] whether that is about bytes. */
    data class Has(val kind: ProviderDigestKind, val contentDerived: Boolean) : ContentWitnessCoverage

    /** The backend declares no digest, and this is why a verify pass has to read the file instead. */
    data class None(val reason: String) : ContentWitnessCoverage
}

/**
 * What a backend's [Streaming] situation is.
 *
 * The same contract as [ChangeFeedCoverage] and for the same reason: a streamed copy is what keeps a large file off the
 * heap, so "this transport streams" and "this one reads the whole file" are both decisions somebody made. A backend that
 * declines says which issue lands it, so the gap is tracked rather than remembered.
 */
sealed interface StreamingCoverage {

    /** The backend moves bytes a buffer at a time; [transport] names what it does it with. */
    data class Has(val transport: String) : StreamingCoverage

    /** The backend moves whole files, and this is the state of that decision. */
    data class None(val reason: String) : StreamingCoverage
}

data class BackendCoverage(
    val backend: String,
    val measuredBy: String,
    val measurement: BackendMeasurement,
    val changeFeed: ChangeFeedCoverage,
    val contentWitness: ContentWitnessCoverage,
    val streaming: StreamingCoverage,
    val reason: String? = null,
    /**
     * Further conformance runs over the same implementation, beyond [measuredBy].
     *
     * One backend can be measured more than once when its two ends are different things to fake: Proton Drive's
     * contract runs against the in-memory gateway *and* against the real gateway over a recording server, and the
     * second run is the one that exercises the transport, the keyring and the crypto. Naming both is what keeps the
     * registry's promise — that nothing runs unregistered — true of a suite that grew a second run rather than a
     * second backend.
     */
    val alsoMeasuredBy: List<String> = emptyList(),
)

/**
 * Every [Backend] implementation in the project and what measures it.
 *
 * It lives in `commonMain` rather than in a test source set because two modules check it: the JVM
 * tests reflect over the implementations on their classpath, and the Android unit tests do the same
 * for the ones only Android can load. Adding a backend without a decision is a build failure in
 * whichever module can see it.
 */
object BackendCoverageRegistry {

    val entries: List<BackendCoverage> = listOf(
        BackendCoverage(
            backend = "wattsync.core.test.FakeBackend",
            contentWitness = ContentWitnessCoverage.None(
                "a test double has no digest of its own: the conformance suite reads whatever a test installs, "
                    + "and inventing one would measure the double rather than the contract",
            ),
            streaming = StreamingCoverage.Has("an in-memory source and sink over the files map"),
            measuredBy = "wattsync.core.test.FakeBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.Has("wattsync.core.test.ScriptedChangeFeed"),
        ),
        BackendCoverage(
            backend = "wattsync.core.local.NioLocalBackend",
            contentWitness = ContentWitnessCoverage.None(
                "a directory on disk reports size and modification time and nothing derived from the content: a "
                    + "filesystem's own checksums are not readable through a portable API, and an Android app has no "
                    + "block-level checksum at all",
            ),
            streaming = StreamingCoverage.Has("Files.newInputStream and newOutputStream on the staged path"),
            measuredBy = "wattsync.core.local.NioLocalBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.None(
                "a directory on disk keeps no journal of what changed while nobody was watching: the " +
                    "scan is the only honest view, and a watcher would miss everything that happened while " +
                    "the app was not running",
            ),
        ),
        BackendCoverage(
            backend = "wattsync.core.webdav.WebDavBackend",
            contentWitness = ContentWitnessCoverage.Has(ProviderDigestKind.PROVIDER_ETAG, contentDerived = false),
            streaming = StreamingCoverage.Has("a GET body channel for reads, and a ByteChannel-backed PUT for writes"),
            measuredBy = "wattsync.core.webdav.WebDavBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.Has("wattsync.core.webdav.WebDavChangeFeed"),
        ),
        BackendCoverage(
            backend = "wattsync.core.sftp.SftpBackend",
            contentWitness = ContentWitnessCoverage.None(
                "SFTP version 3 has no checksum request: a client can list, stat and read, and nothing in the "
                    + "protocol answers \"what digest do you hold\"",
            ),
            streaming = StreamingCoverage.Has(
                "JSch's `get` stream for reads, and a local scratch file the sink uploads at close — JSch's `put` " +
                    "pulls from a stream, so there is no push side to hand it",
            ),
            measuredBy = "wattsync.core.sftp.SftpBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.None(
                "SFTP is a file transfer protocol with no change journal: the server can list a tree and " +
                    "nothing more",
            ),
        ),
        BackendCoverage(
            backend = "wattsync.core.smb.SmbBackend",
            contentWitness = ContentWitnessCoverage.None(
                "SMB2/3's file information classes answer with size, three timestamps, attributes and file ids and "
                    + "no content checksum; the integrity streams NTFS and ReFS keep are not exposed through them",
            ),
            streaming = StreamingCoverage.Has(
                "one smbj file handle per stream, read and written at an offset under the share's mutex",
            ),
            measuredBy = "wattsync.core.smb.SmbBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.None(
                "an SMB share offers no per-collection validator to condition a listing on and no change token a " +
                    "client can resume from. SMB2 CHANGE_NOTIFY and SMB3 directory leases are live watches bound to a " +
                    "session, gone when the process is, so a cursor would be this client's own snapshot of the tree " +
                    "and the walk behind it would cost exactly the scan it claims to replace — which the engines' " +
                    "baseline already holds",
            ),
        ),
        BackendCoverage(
            backend = "wattsync.core.filen.FilenBackend",
            contentWitness = ContentWitnessCoverage.Has(ProviderDigestKind.BLAKE3, contentDerived = true),
            streaming = StreamingCoverage.Has(
                "the 1 MiB chunks filen already transfers: one decrypted chunk for a read, one encrypted chunk per " +
                    "upload for a write, with the drive-write lease held for the sink's lifetime",
            ),
            measuredBy = "wattsync.core.filen.FilenBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.None(
                "filen's public API as used here exposes no change feed: there is no cursor to keep and " +
                    "nothing to ask about what happened while the app was closed",
            ),
        ),
        BackendCoverage(
            backend = "wattsync.core.mega.MegaBackend",
            contentWitness = ContentWitnessCoverage.Has(ProviderDigestKind.CRC64, contentDerived = true),
            streaming = StreamingCoverage.Has(
                "a disk passthrough: the SDK's transfer fills or reads a temporary file, and a stream moves it a buffer at a time",
            ),
            measuredBy = "wattsync.core.mega.MegaBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.Has("wattsync.core.mega.MegaChangeFeed"),
        ),
        BackendCoverage(
            backend = "wattsync.core.proton.ProtonDriveBackend",
            contentWitness = ContentWitnessCoverage.Has(
                ProviderDigestKind.PROVIDER_MANIFEST,
                contentDerived = true,
            ),
            streaming = StreamingCoverage.Has(
                "4 MiB blocks one at a time: ProtonDriveContent.openStream reads, ProtonUploadSink writes",
            ),
            measuredBy = "wattsync.core.proton.ProtonDriveBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.Has("wattsync.core.proton.drive.ProtonDriveFeed"),
            alsoMeasuredBy = listOf("wattsync.core.proton.drive.ProtonDriveGatewayConformanceTest"),
        ),
        BackendCoverage(
            backend = "wattsync.core.vault.VaultBackend",
            contentWitness = ContentWitnessCoverage.None(
                "the only digest a vault side can offer covers ciphertext: the content key and header nonce are "
                    + "random per write, so its digest says nothing about the plaintext a record holds",
            ),
            streaming = StreamingCoverage.Has(
                "the vault format's own 32 KiB chunks: a read decrypts one at a time, a write seals each as it fills",
            ),
            measuredBy = "wattsync.core.vault.VaultBackendConformanceTest",
            measurement = BackendMeasurement.CONFORMANCE,
            changeFeed = ChangeFeedCoverage.None(
                "a vault is a directory of the ciphertext this app wrote: its changes are this app's own " +
                    "writes, already known, and the decrypted view only exists through a scan",
            ),
        ),
        BackendCoverage(
            backend = "wattsync.core.local.SafLocalBackend",
            contentWitness = ContentWitnessCoverage.None(
                "SAF publishes size and modification time and no digest, for the same reason a directory on disk "
                    + "does not",
            ),
            streaming = StreamingCoverage.Has("ContentResolver.openInputStream and openOutputStream"),
            measuredBy = "",
            measurement = BackendMeasurement.OTHER_PLATFORM,
            changeFeed = ChangeFeedCoverage.None(
                "SAF resolves document trees lazily and publishes no journal; Android's own watcher is a " +
                    "UI convenience that stops when the app does",
            ),
            reason = "SAF only exists on Android, so no JVM test can load it, and the Android unit tests " +
                "do not cover it yet: an open gap, recorded rather than passed",
        ),
    )

    /** Every conformance run the registry names, the first one of each entry included. */
    fun measurements(registry: List<BackendCoverage> = entries): List<String> =
        registry.flatMap { listOf(it.measuredBy) + it.alsoMeasuredBy }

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

    /** Entries that declare no witness and do not say why a verify pass must read the file instead. */
    fun undecidedContentWitness(registry: List<BackendCoverage> = entries): List<BackendCoverage> =
        registry.filter {
            val witness = it.contentWitness
            witness is ContentWitnessCoverage.Has && witness.kind.name.isBlank() ||
                witness is ContentWitnessCoverage.None && witness.reason.isBlank()
        }

    /** Entries that move whole files and do not say why, or that name a stream without naming it. */
    fun undecidedStreaming(registry: List<BackendCoverage> = entries): List<BackendCoverage> =
        registry.filter {
            val streaming = it.streaming
            streaming is StreamingCoverage.Has && streaming.transport.isBlank() ||
                streaming is StreamingCoverage.None && streaming.reason.isBlank()
        }

    /** Entries that have no change feed and do not say why the engines will scan them instead. */
    fun undecidedChangeFeed(registry: List<BackendCoverage> = entries): List<BackendCoverage> =
        registry.filter {
            val feed = it.changeFeed
            feed is ChangeFeedCoverage.Has && feed.feed.isBlank() ||
                feed is ChangeFeedCoverage.None && feed.reason.isBlank()
        }
}
