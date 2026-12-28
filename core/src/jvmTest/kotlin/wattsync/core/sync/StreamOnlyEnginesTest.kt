package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.InMemorySyncStateStore
import wattsync.core.state.PairSide
import wattsync.core.spi.Backend
import wattsync.core.test.FakeBackend

/**
 * The engines measured against a backend that refuses to be asked for a file whole.
 *
 * Every test here runs on a file larger than the threshold the decorator guards, and the decorator answers `read` and a
 * `write` of that size by *recording* the call rather than by failing one: an engine that fell back would still finish,
 * and the assertion at the end is what says it did not have to. That is the difference between "the run succeeded" and
 * "the run succeeded without holding the file", which is the whole point of the epic.
 */
class StreamOnlyEnginesTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System
    private val logStore = InMemoryTransferLogStore()

    /** Five mebibytes of bytes that differ from one another, so a truncated or reordered copy is visible. */
    private val big = ByteArray(5 * 1024 * 1024) { (it % 251).toByte() }

    /** What the decorator calls "a file the engine must not hold": anything past one buffer's worth. */
    private val holdLimit = 1024 * 1024

    private val pair = SyncPair(
        id = "pair-1",
        name = "streaming",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = clock.now(),
    )

    /**
     * A backend that answers `read` and a large `write` while saying it had to.
     *
     * The calls are delegated rather than refused, so the run still finishes and the test reports *which* call an engine
     * made instead of a stack trace from inside one.
     */
    private class StreamOnlyBackend(
        private val inner: FakeBackend,
        private val holdLimit: Int,
    ) : Backend by inner {

        val held: MutableList<String> = mutableListOf()

        override suspend fun read(path: String): ByteArray {
            held += "read $path"
            return inner.read(path)
        }

        override suspend fun write(path: String, content: ByteArray) {
            if (content.size > holdLimit) held += "write $path (${content.size} bytes)"
            inner.write(path, content)
        }
    }

    @Test
    fun aBackupOfFiveMegabytesNeverAsksForTheFileWhole() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["big.bin"] = big
        val targetInner = FakeBackend()
        val source = StreamOnlyBackend(sourceInner, holdLimit)
        val target = StreamOnlyBackend(targetInner, holdLimit)

        val summary = BackupEngine(hasher, logStore).run(pair, source, target)

        assertEquals(1, summary.uploadedFiles)
        assertEquals(big.size.toLong(), summary.uploadedBytes)
        assertTrue(targetInner.files.getValue("big.bin").contentEquals(big))
        assertEquals(emptyList(), source.held + target.held, "the backup held the file instead of piping it")
    }

    @Test
    fun aTwoWayPairCopiesBothDirectionsWithoutHoldingTheFile() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["big.bin"] = big
        val targetInner = FakeBackend(exposesFeed = false)
        val source = StreamOnlyBackend(sourceInner, holdLimit)
        val target = StreamOnlyBackend(targetInner, holdLimit)
        val engine = TwoWaySyncEngine(hasher, logStore, InMemorySyncStateStore())

        val up = engine.run(pair.copy(mode = SyncMode.TWO_WAY), source, target)
        assertEquals(1, up.uploadedFiles)
        assertTrue(targetInner.files.getValue("big.bin").contentEquals(big))

        val newer = big.copyOf().also { it[0] = (it[0] + 1).toByte() }
        targetInner.files["big.bin"] = newer
        targetInner.mtimes["big.bin"] = 4_000L
        val down = engine.run(pair.copy(mode = SyncMode.TWO_WAY), source, target)
        assertEquals(1, down.downloadedFiles)
        assertTrue(sourceInner.files.getValue("big.bin").contentEquals(newer))

        assertEquals(emptyList(), source.held + target.held, "a two-way copy held the file in one of its directions")
    }

    @Test
    fun aConflictKeepsBothWithoutHoldingTheFile() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["big.bin"] = big
        val targetInner = FakeBackend(exposesFeed = false)
        val other = big.copyOf().also { it[1] = (it[1] + 1).toByte() }
        targetInner.files["big.bin"] = other
        val source = StreamOnlyBackend(sourceInner, holdLimit)
        val target = StreamOnlyBackend(targetInner, holdLimit)
        val engine = TwoWaySyncEngine(hasher, logStore, InMemorySyncStateStore())

        val summary = engine.run(
            pair.copy(mode = SyncMode.TWO_WAY, conflictPolicy = ConflictPolicy.KEEP_BOTH),
            source,
            target,
        )

        assertEquals(1, summary.conflictFiles)
        val saved = targetInner.files.keys.single { it.contains(".conflict") }
        assertTrue(
            targetInner.files.getValue(saved).contentEquals(other),
            "the target's version is what a keep-both copy preserves",
        )
        assertTrue(targetInner.files.getValue("big.bin").contentEquals(big))
        assertEquals(emptyList(), source.held + target.held, "the conflict copy held the file instead of piping it")
    }

    @Test
    fun aFullCheckHashesWithoutHoldingTheFile() = runTest {
        val targetInner = FakeBackend()
        targetInner.files["big.bin"] = big
        targetInner.mtimes["big.bin"] = 1_000L
        val target = StreamOnlyBackend(targetInner, holdLimit)
        val manifests = InMemoryDigestManifestStore()
        val record = DigestRecords.of(
            digest = FileDigest(
                sha256 = hasher.sha256Hex(big),
                sizeBytes = big.size.toLong(),
                headSha256 = hasher.sha256Hex(big.copyOfRange(0, 0)),
                tailSha256 = hasher.sha256Hex(big.copyOfRange(big.size, big.size)),
            ),
            modifiedAtEpochMillis = 1_000L,
            clock = clock,
        )
        manifests.record(pair.id, PairSide.TARGET, "big.bin", record)

        val summary = VerifyEngine(hasher, manifests, logStore).run(
            pair,
            FakeBackend(exposesFeed = false),
            target,
            IntegrityDepth.FULL,
        )

        assertEquals(1, summary.matched, "the five megabytes were hashed and matched the record")
        assertEquals(0, summary.mismatched)
        assertEquals(big.size.toLong(), summary.bytesRead)
        assertEquals(emptyList(), target.held, "a FULL check held the file instead of hashing it as it went")
    }
}
