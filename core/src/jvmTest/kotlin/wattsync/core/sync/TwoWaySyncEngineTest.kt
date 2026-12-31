package wattsync.core.sync

import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferResult
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.Backend
import wattsync.core.spi.ChangeFeed
import wattsync.core.state.InMemorySyncStateStore
import wattsync.core.test.FakeBackend
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.Streaming

class TwoWaySyncEngineTest {

    private lateinit var logStore: InMemoryTransferLogStore
    private lateinit var stateStore: InMemorySyncStateStore
    private lateinit var source: FakeBackend
    private lateinit var target: FakeBackend
    private lateinit var engine: TwoWaySyncEngine

    private val pair = SyncPair(
        id = "pair-1",
        name = "test",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        mode = SyncMode.TWO_WAY,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @BeforeTest
    fun setup() {
        logStore = InMemoryTransferLogStore()
        stateStore = InMemorySyncStateStore()
        source = FakeBackend(exposesFeed = false)
        target = FakeBackend()
        engine = TwoWaySyncEngine(MessageDigestHasher(), logStore, stateStore)
    }

    @Test
    fun firstRunMergesBothSides() = runTest {
        source.files["a.txt"] = "from-source".encodeToByteArray()
        target.files["b.txt"] = "from-target".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(1, summary.downloadedFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("from-source".encodeToByteArray()))
        assertTrue(source.files["b.txt"]!!.contentEquals("from-target".encodeToByteArray()))
    }

    @Test
    fun firstRunIdenticalFilesConvergeWithoutTransfer() = runTest {
        source.files["a.txt"] = "same".encodeToByteArray()
        target.files["a.txt"] = "same".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(0, summary.uploadedFiles)
        assertEquals(0, summary.downloadedFiles)
        assertEquals(0, summary.conflictFiles)
        assertTrue(stateStore.allForPair("pair-1").containsKey("a.txt"))
    }

    @Test
    fun unchangedFilesAreNotRetransferred() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        val summary = engine.run(pair, source, target)
        assertEquals(0, summary.uploadedFiles)
        assertEquals(0, summary.downloadedFiles)
        assertEquals(1, summary.unchangedFiles)
    }

    @Test
    fun sourceChangePropagatesToTarget() = runTest {
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        source.files["a.txt"] = "v2".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(0, summary.downloadedFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("v2".encodeToByteArray()))
    }

    @Test
    fun targetChangePropagatesToSource() = runTest {
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        target.files["a.txt"] = "v2".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.downloadedFiles)
        assertEquals(0, summary.uploadedFiles)
        assertTrue(source.files["a.txt"]!!.contentEquals("v2".encodeToByteArray()))
    }

    @Test
    fun sourceDeletePropagatesToTarget() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        source.files.remove("a.txt")
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.deletedFiles)
        assertFalse(target.files.containsKey("a.txt"))
    }

    @Test
    fun targetDeletePropagatesToSource() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        target.files.remove("a.txt")
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.deletedFiles)
        assertFalse(source.files.containsKey("a.txt"))
    }

    @Test
    fun bothSidesDeletedClearsBaseline() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        source.files.remove("a.txt")
        target.files.remove("a.txt")
        val summary = engine.run(pair, source, target)
        assertEquals(0, summary.deletedFiles)
        assertFalse(stateStore.allForPair("pair-1").containsKey("a.txt"))
    }

    @Test
    fun keepOnTargetBlocksDeletePropagationAndIsStable() = runTest {
        val keeping = pair.copy(deletionPolicy = DeletionPolicy.KEEP_ON_TARGET)
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(keeping, source, target)
        source.files.remove("a.txt")
        val summary = engine.run(keeping, source, target)
        assertEquals(0, summary.deletedFiles)
        assertTrue(target.files.containsKey("a.txt"))
        val rerun = engine.run(keeping, source, target)
        assertEquals(0, rerun.deletedFiles)
        assertEquals(0, rerun.uploadedFiles)
        assertEquals(0, rerun.downloadedFiles)
        assertTrue(target.files.containsKey("a.txt"))
    }

    @Test
    fun versionedDeleteMovesFileToVersions() = runTest {
        val versioned = pair.copy(deletionPolicy = DeletionPolicy.VERSIONED)
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(versioned, source, target)
        source.files.remove("a.txt")
        val summary = engine.run(versioned, source, target)
        assertEquals(1, summary.deletedFiles)
        assertFalse(target.files.containsKey("a.txt"))
        val versions = target.files.filterKeys { it.startsWith(".wattsync-versions/") && it.endsWith("a.txt") }
        assertEquals(1, versions.size)
        assertTrue(versions.values.first().contentEquals("hello".encodeToByteArray()))
    }

    @Test
    fun conflictSourceWins() = runTest {
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("source-version".encodeToByteArray()))
        val conflicts = logStore.allEntries().filter { it.direction == TransferDirection.CONFLICT }
        assertEquals(1, conflicts.size)
        assertEquals(TransferResult.SUCCESS, conflicts.first().result)
    }

    @Test
    fun conflictTargetWins() = runTest {
        val targetWins = pair.copy(conflictPolicy = ConflictPolicy.TARGET_WINS)
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        val summary = engine.run(targetWins, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(source.files["a.txt"]!!.contentEquals("target-version".encodeToByteArray()))
    }

    @Test
    fun conflictNewestWinsPicksNewerSource() = runTest {
        val newest = pair.copy(conflictPolicy = ConflictPolicy.NEWEST_WINS)
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        source.mtimes["a.txt"] = 2000L
        target.mtimes["a.txt"] = 1000L
        val summary = engine.run(newest, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("source-version".encodeToByteArray()))
    }

    @Test
    fun conflictNewestWinsPicksNewerTarget() = runTest {
        val newest = pair.copy(conflictPolicy = ConflictPolicy.NEWEST_WINS)
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        source.mtimes["a.txt"] = 1000L
        target.mtimes["a.txt"] = 2000L
        val summary = engine.run(newest, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(source.files["a.txt"]!!.contentEquals("target-version".encodeToByteArray()))
    }

    @Test
    fun conflictNewestWinsWithoutMtimesFallsBackToManual() = runTest {
        val newest = pair.copy(conflictPolicy = ConflictPolicy.NEWEST_WINS)
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        val summary = engine.run(newest, source, target)
        assertEquals(1, summary.conflictFiles)
        assertEquals(0, summary.uploadedFiles)
        assertEquals(0, summary.downloadedFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("target-version".encodeToByteArray()))
        val conflicts = logStore.allEntries().filter { it.direction == TransferDirection.CONFLICT }
        assertEquals(TransferResult.PARTIAL, conflicts.first().result)
    }

    @Test
    fun conflictKeepBothPreservesTargetVersion() = runTest {
        val keepBoth = pair.copy(conflictPolicy = ConflictPolicy.KEEP_BOTH)
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        val summary = engine.run(keepBoth, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("source-version".encodeToByteArray()))
        val conflictCopies = target.files.filterKeys { it.contains(".conflict-") }
        assertEquals(1, conflictCopies.size)
        assertTrue(conflictCopies.values.first().contentEquals("target-version".encodeToByteArray()))
        val rerun = engine.run(keepBoth, source, target)
        assertEquals(0, rerun.uploadedFiles)
        assertEquals(0, rerun.downloadedFiles)
        assertEquals(0, rerun.conflictFiles)
    }

    @Test
    fun conflictManualSkipsAndRedetectsOnRerun() = runTest {
        val manual = pair.copy(conflictPolicy = ConflictPolicy.MANUAL)
        source.files["a.txt"] = "source-version".encodeToByteArray()
        target.files["a.txt"] = "target-version".encodeToByteArray()
        val summary = engine.run(manual, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(source.files["a.txt"]!!.contentEquals("source-version".encodeToByteArray()))
        assertTrue(target.files["a.txt"]!!.contentEquals("target-version".encodeToByteArray()))
        val rerun = engine.run(manual, source, target)
        assertEquals(1, rerun.conflictFiles)
    }

    @Test
    fun deleteVsEditConflictSourceWinsDeletesTarget() = runTest {
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        source.files.remove("a.txt")
        target.files["a.txt"] = "edited-on-target".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.conflictFiles)
        assertFalse(target.files.containsKey("a.txt"))
    }

    @Test
    fun deleteVsEditConflictBlockedByKeepOnTarget() = runTest {
        val keeping = pair.copy(deletionPolicy = DeletionPolicy.KEEP_ON_TARGET)
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(keeping, source, target)
        source.files.remove("a.txt")
        target.files["a.txt"] = "edited-on-target".encodeToByteArray()
        val summary = engine.run(keeping, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("edited-on-target".encodeToByteArray()))
        val conflicts = logStore.allEntries().filter { it.direction == TransferDirection.CONFLICT }
        assertEquals(TransferResult.PARTIAL, conflicts.last().result)
    }

    @Test
    fun deleteVsEditConflictKeepBothResurrectsExistingFile() = runTest {
        val keepBoth = pair.copy(conflictPolicy = ConflictPolicy.KEEP_BOTH)
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(keepBoth, source, target)
        source.files.remove("a.txt")
        target.files["a.txt"] = "edited-on-target".encodeToByteArray()
        val summary = engine.run(keepBoth, source, target)
        assertEquals(1, summary.conflictFiles)
        assertTrue(source.files["a.txt"]!!.contentEquals("edited-on-target".encodeToByteArray()))
    }

    @Test
    fun scanReadFailureIsLoggedAndSkipped() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        source.failReadsFor = "a.txt"
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.failedFiles)
        assertTrue(target.files.containsKey("b.txt"))
        assertFalse(target.files.containsKey("a.txt"))
    }

    @Test
    fun failedUploadDoesNotUpdateBaseline() = runTest {
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        source.files["a.txt"] = "v2".encodeToByteArray()
        target.failWritesFor = ".wattsync-tmp-a.txt"
        val failed = engine.run(pair, source, target)
        assertEquals(1, failed.failedFiles)
        target.failWritesFor = null
        val retry = engine.run(pair, source, target)
        assertEquals(1, retry.uploadedFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("v2".encodeToByteArray()))
    }

    @Test
    fun nonTwoWayModeIsRejected() = runTest {
        val backup = pair.copy(mode = SyncMode.BACKUP)
        assertFailsWith<IllegalArgumentException> {
            engine.run(backup, source, target)
        }
    }

    @Test
    fun vaultConfiguredPairsAreAccepted() = runTest {
        val encrypted = pair.copy(
            source = pair.source.copy(encryption = SideEncryption.CRYPTOMATOR_VAULT, vaultId = "v1"),
        )
        source.files["a.txt"] = "hello".encodeToByteArray()
        val summary = engine.run(encrypted, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertTrue(target.files.containsKey("a.txt"))
    }

    /**
     * The vault format cannot say "this file changed since you read it": a content key and a header
     * nonce are random per write, so two ciphertexts of one path carry no version to compare. What is
     * left is the metadata the storage layer reports, read as late as the write allows. When it moved
     * the file is left alone, so the next run sees both sides changed and applies the conflict
     * policy — better than one version disappearing with nothing said.
     */
    @Test
    fun aTargetChangedDuringTheWriteIsLeftAloneInsteadOfOverwritten() = runTest {
        source.files["a.txt"] = "from-source".encodeToByteArray()
        target.files["a.txt"] = "older".encodeToByteArray()
        val racing = RacingTarget(target) { target.write("a.txt", "changed elsewhere".encodeToByteArray()) }

        val summary = engine.run(pair, source, racing)

        assertEquals("changed elsewhere", target.files["a.txt"]!!.decodeToString())
        assertEquals(0, summary.uploadedFiles)
        assertEquals(1, summary.conflictFiles)
    }

    @Test
    fun anUndisturbedWriteStillLands() = runTest {
        source.files["a.txt"] = "from-source".encodeToByteArray()
        val quiet = RacingTarget(target) { }

        val summary = engine.run(pair, source, quiet)

        assertEquals("from-source", target.files["a.txt"]!!.decodeToString())
        assertEquals(1, summary.uploadedFiles)
        assertEquals(0, summary.conflictFiles)
    }

    /**
     * Lets another client act while this run is staging its write.
     *
     * The moment a write is staged is the sink opening, or the whole-file `write` where a backend declines streaming, so
     * both are hooked: an engine that streamed would otherwise stage past the race and never be measured against it.
     */
    private class RacingTarget(
        private val inner: FakeBackend,
        private val race: suspend () -> Unit,
    ) : Backend by inner {

        private var raced = false

        override val changeFeed: ChangeFeed? get() = null

        override val streaming: Streaming = object : Streaming {

            override suspend fun openSource(path: String): ByteSource {
                val streamed = inner.streaming ?: throw IllegalStateException("the fake backend streams")
                return streamed.openSource(path)
            }

            override suspend fun openSink(path: String): ByteSink {
                raceOnce()
                val streamed = inner.streaming ?: throw IllegalStateException("the fake backend streams")
                return streamed.openSink(path)
            }
        }

        override suspend fun write(path: String, content: ByteArray) {
            raceOnce()
            inner.write(path, content)
        }

        private suspend fun raceOnce() {
            if (raced) return
            raced = true
            race()
        }
    }

    @Test
    fun anUnchangedFileKeepsTheRecordItsCopyWrote() = runTest {
        val manifests = wattsync.core.state.InMemoryDigestManifestStore()
        val engine = TwoWaySyncEngine(MessageDigestHasher(), logStore, stateStore, manifests = manifests)
        val bytes = ByteArray(VerifyEngine.CHUNK_BYTES + 512) { (it % 251).toByte() }
        source.files["a.bin"] = bytes
        engine.run(pair, source, target)

        val copied = manifests.allForPair(pair.id)[wattsync.core.state.PairSide.TARGET]!!.getValue("a.bin")
        assertEquals(2, copied.chunkSha256?.size, "the copy recorded chunk digests")
        assertTrue(copied.headSha256 != null, "and the slices a sample check compares")

        val second = engine.run(pair, source, target)

        assertEquals(1, second.unchangedFiles)
        val unchanged = manifests.allForPair(pair.id)[wattsync.core.state.PairSide.TARGET]!!.getValue("a.bin")
        assertEquals(copied.chunkSha256, unchanged.chunkSha256, "a run that read nothing does not erase what a read found")
        assertEquals(copied.headSha256, unchanged.headSha256)
        assertEquals(copied.tailSha256, unchanged.tailSha256)
        assertTrue(unchanged.chunkPlan() != null, "so a FULL pass can still resume at a chunk boundary")

        val sample = VerifyEngine(MessageDigestHasher(), manifests, logStore)
            .run(pair, source, target, IntegrityDepth.SAMPLE)
        assertEquals(0, sample.unrecorded, "and the sample depth still has something to compare")
        assertEquals(2, sample.matched)
    }

    @Test
    fun aChangedFileGetsTheRecordItsNewCopyWrote() = runTest {
        val manifests = wattsync.core.state.InMemoryDigestManifestStore()
        val engine = TwoWaySyncEngine(MessageDigestHasher(), logStore, stateStore, manifests = manifests)
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        source.files["a.txt"] = "v2".encodeToByteArray()

        engine.run(pair, source, target)

        val now = manifests.allForPair(pair.id)[wattsync.core.state.PairSide.TARGET]!!.getValue("a.txt")
        assertEquals(MessageDigestHasher().sha256Hex("v2".encodeToByteArray()), now.sha256)
        assertTrue(now.headSha256 != null, "a file whose digest moved is described by the copy that wrote it")
        assertTrue(now.chunkSha256?.isNotEmpty() == true)
    }
}
