package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.log.TransferDirection
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.Backend
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.Streaming
import wattsync.core.test.FakeBackend

/**
 * What a file costs a backup run, measured in the only currency that matters for a large tree: reads and writes.
 *
 * The pre-filter compares a source's own size and modification time with the ones recorded beside the last successful
 * upload, so an untouched tree is walked without a byte being read. The digest stays authoritative for everything the
 * pre-filter cannot answer, and these three cases are the whole of it: unchanged, touched but identical, and changed.
 */
class BackupPrefilterTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System
    private val logStore = InMemoryTransferLogStore()

    private val pair = SyncPair(
        id = "pair-1",
        name = "prefilter",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = clock.now(),
    )

    /** A backend that is the fake, plus a count of how often a file was opened to be read or written. */
    private class CountingBackend(private val inner: FakeBackend) : Backend by inner {

        var reads: Int = 0
        var writes: Int = 0

        override val streaming: Streaming = object : Streaming {

            override suspend fun openSource(path: String): ByteSource {
                reads += 1
                val streamed = inner.streaming ?: error("the fake backend streams")
                return streamed.openSource(path)
            }

            override suspend fun openSink(path: String): ByteSink {
                writes += 1
                val streamed = inner.streaming ?: error("the fake backend streams")
                return streamed.openSink(path)
            }
        }
    }

    @Test
    fun anUnchangedFileIsSkippedWithoutBeingRead() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["a.txt"] = "hello".encodeToByteArray()
        sourceInner.mtimes["a.txt"] = 1_000L
        val source = CountingBackend(sourceInner)
        val target = CountingBackend(FakeBackend())
        val engine = BackupEngine(hasher, logStore)

        engine.run(pair, source, target)
        assertEquals(2, source.reads, "the first run reads twice: the digest that decides, then the copy that moves it")

        source.reads = 0
        val second = engine.run(pair, source, target)

        assertEquals(0, source.reads, "an unchanged file costs nothing: its size and time answer for it")
        assertEquals(1, second.skippedFiles)
        assertEquals(0, second.uploadedFiles)
        val skip = logStore.entriesForPair(pair.id).last { it.direction == TransferDirection.SKIP }
        assertEquals("unchanged since the last upload", skip.reason, "the skip says why it was made")
        assertEquals(null, skip.errorMessage, "and it is not reported as a problem")
    }

    @Test
    fun aTouchedFileWithTheSameContentCostsOneReadAndNoWrite() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["a.txt"] = "hello".encodeToByteArray()
        sourceInner.mtimes["a.txt"] = 1_000L
        val source = CountingBackend(sourceInner)
        val target = CountingBackend(FakeBackend())
        val engine = BackupEngine(hasher, logStore)
        engine.run(pair, source, target)

        sourceInner.mtimes["a.txt"] = 2_000L
        source.reads = 0
        target.writes = 0
        val second = engine.run(pair, source, target)

        assertEquals(1, source.reads, "the modification time moved, so the digest has to be computed again")
        assertEquals(0, target.writes, "and it matched, so nothing was written")
        assertEquals(1, second.skippedFiles)
        val skip = logStore.entriesForPair(pair.id).last { it.direction == TransferDirection.SKIP }
        assertEquals("the digest matched the last upload", skip.reason)
    }

    @Test
    fun aChangedFileCostsTheDigestPassAndOneWrite() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["a.txt"] = "hello".encodeToByteArray()
        sourceInner.mtimes["a.txt"] = 1_000L
        val source = CountingBackend(sourceInner)
        val target = CountingBackend(FakeBackend())
        val engine = BackupEngine(hasher, logStore)
        engine.run(pair, source, target)

        sourceInner.files["a.txt"] = "hello again".encodeToByteArray()
        sourceInner.mtimes["a.txt"] = 3_000L
        source.reads = 0
        target.writes = 0
        val second = engine.run(pair, source, target)

        assertEquals(2, source.reads, "two passes: the digest that decides, then the copy that moves it")
        assertEquals(1, target.writes)
        assertEquals(1, second.uploadedFiles)
    }

    @Test
    fun thePreFilterDoesNotChangeWhatARunThinksVanished() = runTest {
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["kept.txt"] = "kept".encodeToByteArray()
        sourceInner.files["gone.txt"] = "gone".encodeToByteArray()
        sourceInner.mtimes["kept.txt"] = 1_000L
        sourceInner.mtimes["gone.txt"] = 1_000L
        val targetInner = FakeBackend()
        val source = CountingBackend(sourceInner)
        val target = CountingBackend(targetInner)
        val engine = BackupEngine(hasher, logStore)
        engine.run(pair.copy(deletionPolicy = DeletionPolicy.PROPAGATE), source, target)

        sourceInner.files.remove("gone.txt")
        val second = engine.run(pair.copy(deletionPolicy = DeletionPolicy.PROPAGATE), source, target)

        assertEquals(1, second.deletedFiles, "a file the source no longer lists is still a deletion to propagate")
        assertEquals(1, second.skippedFiles)
        assertTrue(targetInner.files.containsKey("kept.txt"))
    }

    @Test
    fun aSkippedFileKeepsTheChunkDigestsItsUploadRecorded() = runTest {
        val manifests = wattsync.core.state.InMemoryDigestManifestStore()
        val bytes = ByteArray(VerifyEngine.CHUNK_BYTES + 1024) { (it % 251).toByte() }
        val sourceInner = FakeBackend(exposesFeed = false)
        sourceInner.files["a.bin"] = bytes
        sourceInner.mtimes["a.bin"] = 1_000L
        val targetInner = FakeBackend()
        val engine = BackupEngine(hasher, logStore, manifests = manifests)
        engine.run(pair, CountingBackend(sourceInner), CountingBackend(targetInner))

        val uploaded = manifests.allForPair(pair.id)[wattsync.core.state.PairSide.TARGET]!!.getValue("a.bin")
        assertEquals(2, uploaded.chunkSha256?.size, "four mebibytes and a kibibyte is two chunks")

        val second = engine.run(pair, CountingBackend(sourceInner), CountingBackend(targetInner))

        assertEquals(1, second.skippedFiles)
        val skipped = manifests.allForPair(pair.id)[wattsync.core.state.PairSide.TARGET]!!.getValue("a.bin")
        assertEquals(uploaded.chunkSha256, skipped.chunkSha256, "the skip writes back the digests it already had")
        assertEquals(uploaded.chunkBytes, skipped.chunkBytes)
        assertEquals(uploaded.headSha256, skipped.headSha256, "and the slices a sample check compares")
        assertTrue(skipped.chunkPlan() != null, "so a stopped FULL pass can still resume against this record")
    }
}
