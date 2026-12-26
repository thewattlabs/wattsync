package wattsync.core.mega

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
import wattsync.core.spi.BackendCoverageRegistry
import wattsync.core.spi.ContentWitnessCoverage
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.state.DigestRecord
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.PairSide
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.VerifyEngine
import wattsync.core.test.FakeMegaGateway

/**
 * MEGA's fingerprint as a witness: what it answers, what it costs, and what a check reports when it moves.
 *
 * The point of the witness is that it answers without transferring anything, so the assertions that matter are the ones
 * about downloads — a check that found damage by downloading would pass every other assertion here.
 */
class MegaWitnessTest {

    private val hasher = MessageDigestHasher()
    private val gateway = FakeMegaGateway()
    private val backend = MegaBackend(gateway)

    private fun pair() = SyncPair(
        id = "pair-mega",
        name = "MEGA",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.MEGA_IO, "mega", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        schedule = null,
        allowMassDeletion = true,
        createdAt = Clock.System.now(),
    )

    private fun record(value: String, kind: ProviderDigestKind, text: String) = DigestRecord(
        sha256 = hasher.sha256Hex(text.encodeToByteArray()),
        sizeBytes = text.length.toLong(),
        modifiedAtEpochMillis = null,
        recordedAtEpochMillis = 0,
        providerDigest = value,
        providerDigestKind = kind,
    )

    @Test
    fun theWitnessAnswersTheFingerprintWithoutDownloadingAnything(): Unit = runBlocking {
        backend.write("file.txt", "content".encodeToByteArray())
        val entry = backend.list("").single { it.path == "file.txt" }
        val witness = assertNotNull(backend.contentWitness)

        val answer = assertNotNull(witness.digest(entry))

        assertEquals(ProviderDigestKind.CRC64, answer.kind)
        assertEquals(true, witness.contentDerived)
        assertEquals(0, gateway.downloadCalls, "a witness answers from the node, not from the file")
    }

    @Test
    fun aDirectoryAnswersNothing(): Unit = runBlocking {
        backend.createDirectory("folder")
        val witness = assertNotNull(backend.contentWitness)

        assertNull(witness.digest(backend.list("").single { it.path == "folder" }))
        assertEquals(0, gateway.downloadCalls)
    }

    @Test
    fun aChangedFingerprintIsReportedWithNoContentRead(): Unit = runBlocking {
        backend.write("file.txt", "original".encodeToByteArray())
        val entry = backend.list("").single()
        val first = assertNotNull(assertNotNull(backend.contentWitness).digest(entry))

        val manifests = InMemoryDigestManifestStore()
        manifests.record("pair-mega", PairSide.TARGET, "file.txt", record(first.value, first.kind, "original"))
        val downloadsBefore = gateway.downloadCalls

        val matched = VerifyEngine(hasher, manifests, InMemoryTransferLogStore())
            .run(pair(), backend, backend, IntegrityDepth.WITNESS)
        assertEquals(1, matched.matched, "the node still reports the fingerprint this app recorded")
        assertEquals(0, matched.bytesRead)

        backend.write("file.txt", "replaced".encodeToByteArray())
        val changed = VerifyEngine(hasher, manifests, InMemoryTransferLogStore())
            .run(pair(), backend, backend, IntegrityDepth.WITNESS)

        assertEquals(1, changed.mismatched, "a different fingerprint is the finding")
        assertEquals(0, changed.bytesRead)
        assertEquals(downloadsBefore, gateway.downloadCalls, "no pass here downloaded the file")
    }

    @Test
    fun theRegistrySaysWhatMegaDeclares(): Unit {
        val coverage = BackendCoverageRegistry.entries
            .firstOrNull { it.backend == "wattsync.core.mega.MegaBackend" }
            ?: fail("MEGA must be in the coverage registry")
        val witness = coverage.contentWitness
        if (witness !is ContentWitnessCoverage.Has) fail("MEGA must declare a witness, not a reason")
        assertEquals(ProviderDigestKind.CRC64, witness.kind)
        assertEquals(true, witness.contentDerived)
    }
}
