package wattsync.core.proton.drive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.proton.ProtonDriveBackend
import wattsync.core.spi.BackendCoverageRegistry
import wattsync.core.spi.ContentWitnessCoverage
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.state.DigestRecord
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.PairSide
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.VerifyEngine
import wattsync.core.test.FakeProtonDriveGateway

/**
 * The revision manifest as a witness, measured through the backend rather than the SDK.
 *
 * The fake stands in for a gateway that has verified the signature, which is the only state in which a real one answers:
 * a revision this client cannot verify throws, and `ProtonDriveGateway.contentDigest` says why.
 */
class ProtonWitnessTest {

    private val hasher = MessageDigestHasher()
    private val gateway = FakeProtonDriveGateway()
    private val backend = ProtonDriveBackend(gateway)

    private fun pair() = SyncPair(
        id = "pair-proton",
        name = "Proton",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.PROTON_DRIVE, "proton", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        schedule = null,
        allowMassDeletion = true,
        createdAt = Clock.System.now(),
    )

    @Test
    fun theWitnessAnswersTheManifestWithoutDownloadingABlock(): Unit = runBlocking {
        backend.write("file.txt", "content".encodeToByteArray())
        val entry = backend.list("").single { it.path == "file.txt" }
        val witness = assertNotNull(backend.contentWitness)

        val answer = assertNotNull(witness.digest(entry))

        assertEquals(ProviderDigestKind.PROVIDER_MANIFEST, answer.kind)
        assertEquals(true, witness.contentDerived)
        assertEquals(0, gateway.downloadCalls, "a manifest read is not a block download")
    }

    @Test
    fun aFolderAnswersNothing(): Unit = runBlocking {
        backend.createDirectory("folder")
        val witness = assertNotNull(backend.contentWitness)

        assertNull(witness.digest(backend.list("").single { it.path == "folder" }))
        assertEquals(0, gateway.downloadCalls)
    }

    @Test
    fun aChangedManifestIsReportedWithNoContentRead(): Unit = runBlocking {
        backend.write("file.txt", "original".encodeToByteArray())
        val first = assertNotNull(assertNotNull(backend.contentWitness).digest(backend.list("").single()))
        val manifests = InMemoryDigestManifestStore()
        manifests.record(
            "pair-proton",
            PairSide.TARGET,
            "file.txt",
            DigestRecord(
                sha256 = hasher.sha256Hex("original".encodeToByteArray()),
                sizeBytes = 8,
                modifiedAtEpochMillis = null,
                recordedAtEpochMillis = 0,
                providerDigest = first.value,
                providerDigestKind = first.kind,
            ),
        )
        val downloadsBefore = gateway.downloadCalls

        val matched = VerifyEngine(hasher, manifests, InMemoryTransferLogStore())
            .run(pair(), backend, backend, IntegrityDepth.WITNESS)
        assertEquals(1, matched.matched)
        assertEquals(0, matched.bytesRead)

        backend.write("file.txt", "replaced".encodeToByteArray())
        val changed = VerifyEngine(hasher, manifests, InMemoryTransferLogStore())
            .run(pair(), backend, backend, IntegrityDepth.WITNESS)

        assertEquals(1, changed.mismatched)
        assertEquals(downloadsBefore, gateway.downloadCalls, "no pass here fetched a block")
    }

    @Test
    fun theRegistrySaysWhatProtonDeclares(): Unit {
        val coverage = BackendCoverageRegistry.entries
            .firstOrNull { it.backend == "wattsync.core.proton.ProtonDriveBackend" }
            ?: fail("Proton must be in the coverage registry")
        val witness = coverage.contentWitness
        if (witness !is ContentWitnessCoverage.Has) fail("Proton must declare a witness, not a reason")
        assertEquals(ProviderDigestKind.PROVIDER_MANIFEST, witness.kind)
    }
}
