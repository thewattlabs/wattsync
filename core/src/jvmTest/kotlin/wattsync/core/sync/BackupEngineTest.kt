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
import wattsync.core.test.FakeBackend
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupEngineTest {

    private lateinit var logStore: InMemoryTransferLogStore
    private lateinit var source: FakeBackend
    private lateinit var target: FakeBackend
    private lateinit var engine: BackupEngine

    private val pair = SyncPair(
        id = "pair-1",
        name = "test",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @BeforeTest
    fun setup() {
        logStore = InMemoryTransferLogStore()
        source = FakeBackend(exposesFeed = false)
        target = FakeBackend()
        engine = BackupEngine(MessageDigestHasher(), logStore)
    }

    @Test
    fun firstRunUploadsAllFiles() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["sub/b.txt"] = "world".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(2, summary.scannedFiles)
        assertEquals(2, summary.uploadedFiles)
        assertEquals(0, summary.skippedFiles)
        assertEquals(0, summary.failedFiles)
        assertEquals(10, summary.uploadedBytes)
        assertTrue(target.files["a.txt"]!!.contentEquals("hello".encodeToByteArray()))
        assertTrue(target.files["sub/b.txt"]!!.contentEquals("world".encodeToByteArray()))
        assertFalse(target.files.keys.any { it.startsWith(".wattsync-tmp") })
    }

    @Test
    fun secondRunSkipsUnchangedFiles() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.skippedFiles)
        assertEquals(0, summary.uploadedFiles)
        val skips = logStore.allEntries().filter { it.direction == TransferDirection.SKIP }
        assertEquals(1, skips.size)
        assertEquals(TransferResult.SUCCESS, skips.first().result)
    }

    @Test
    fun changedFileIsReuploaded() = runTest {
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        source.files["a.txt"] = "v2-updated".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(0, summary.skippedFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("v2-updated".encodeToByteArray()))
    }

    @Test
    fun newFileIsUploadedOnRerun() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        source.files["new.txt"] = "new".encodeToByteArray()
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(1, summary.skippedFiles)
        assertTrue(target.files.containsKey("new.txt"))
    }

    @Test
    fun skipRequiresTargetFileToStillExist() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        target.files.remove("a.txt")
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(0, summary.skippedFiles)
    }

    @Test
    fun keepOnTargetNeverDeletes() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        engine.run(pair, source, target)
        source.files.remove("b.txt")
        val summary = engine.run(pair, source, target)
        assertEquals(0, summary.deletedFiles)
        assertTrue(target.files.containsKey("b.txt"))
    }

    @Test
    fun propagateDeletesTargetOnlyFilesAfterBaseline() = runTest {
        val propagating = pair.copy(deletionPolicy = DeletionPolicy.PROPAGATE)
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        engine.run(propagating, source, target)
        source.files.remove("b.txt")
        val summary = engine.run(propagating, source, target)
        assertEquals(1, summary.deletedFiles)
        assertFalse(target.files.containsKey("b.txt"))
        assertTrue(target.files.containsKey("a.txt"))
        val deletes = logStore.allEntries().filter { it.direction == TransferDirection.DELETE }
        assertEquals(1, deletes.size)
        assertEquals("b.txt", deletes.first().relativePath)
    }

    @Test
    fun propagateDoesNotDeleteOnFirstRun() = runTest {
        val propagating = pair.copy(deletionPolicy = DeletionPolicy.PROPAGATE)
        target.files["preexisting.txt"] = "old".encodeToByteArray()
        source.files["a.txt"] = "hello".encodeToByteArray()
        val summary = engine.run(propagating, source, target)
        assertEquals(0, summary.deletedFiles)
        assertTrue(target.files.containsKey("preexisting.txt"))
    }

    @Test
    fun versionedKeepsCopyOfOverwrittenFile() = runTest {
        val versioned = pair.copy(deletionPolicy = DeletionPolicy.VERSIONED)
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(versioned, source, target)
        source.files["a.txt"] = "v2".encodeToByteArray()
        val summary = engine.run(versioned, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(1, summary.versionedFiles)
        assertTrue(target.files["a.txt"]!!.contentEquals("v2".encodeToByteArray()))
        val versions = target.files.filterKeys { it.startsWith(".wattsync-versions/") }
        assertEquals(1, versions.size)
        assertTrue(versions.values.first().contentEquals("v1".encodeToByteArray()))
    }

    @Test
    fun versionedMovesDeletedFilesToVersions() = runTest {
        val versioned = pair.copy(deletionPolicy = DeletionPolicy.VERSIONED)
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        engine.run(versioned, source, target)
        source.files.remove("b.txt")
        val summary = engine.run(versioned, source, target)
        assertEquals(1, summary.deletedFiles)
        assertFalse(target.files.containsKey("b.txt"))
        val versions = target.files.filterKeys { it.startsWith(".wattsync-versions/") && it.endsWith("b.txt") }
        assertEquals(1, versions.size)
        assertTrue(versions.values.first().contentEquals("bye".encodeToByteArray()))
    }

    @Test
    fun systemDirectoriesAreNotTouched() = runTest {
        val propagating = pair.copy(deletionPolicy = DeletionPolicy.PROPAGATE)
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(propagating, source, target)
        target.files[".wattsync-versions/123/old.txt"] = "old".encodeToByteArray()
        val summary = engine.run(propagating, source, target)
        assertEquals(0, summary.deletedFiles)
        assertTrue(target.files.containsKey(".wattsync-versions/123/old.txt"))
    }

    @Test
    fun failedUploadIsLoggedCountedAndCleanedUp() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        target.failWritesFor = ".wattsync-tmp-a.txt"
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.failedFiles)
        assertEquals(0, summary.uploadedFiles)
        assertFalse(target.files.keys.any { it.startsWith(".wattsync-tmp") })
        val failures = logStore.allEntries().filter { it.result == TransferResult.FAILED }
        assertEquals(1, failures.size)
        assertEquals("a.txt", failures.first().relativePath)
        assertTrue(failures.first().errorMessage!!.contains("injected write failure"))
    }

    @Test
    fun failedReadIsLoggedAndCounted() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        source.failReadsFor = "a.txt"
        val summary = engine.run(pair, source, target)
        assertEquals(1, summary.failedFiles)
        assertEquals(1, summary.uploadedFiles)
        assertTrue(target.files.containsKey("b.txt"))
    }

    @Test
    fun nonBackupModeIsRejected() = runTest {
        val twoWay = pair.copy(mode = SyncMode.TWO_WAY)
        assertFailsWith<IllegalArgumentException> {
            engine.run(twoWay, source, target)
        }
    }

    @Test
    fun vaultConfiguredPairsAreAccepted() = runTest {
        val encrypted = pair.copy(
            target = pair.target.copy(encryption = SideEncryption.CRYPTOMATOR_VAULT, vaultId = "v1"),
        )
        source.files["a.txt"] = "hello".encodeToByteArray()
        val summary = engine.run(encrypted, source, target)
        assertEquals(1, summary.uploadedFiles)
        assertTrue(target.files.containsKey("a.txt"))
    }

    @Test
    fun aVersionedCopyKeepsTheOldFileWithoutReadingItWhole() = runTest {
        val versioned = pair.copy(deletionPolicy = DeletionPolicy.VERSIONED)
        val inner = FakeBackend()
        val watchful = WholeFileWatcher(inner)
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(versioned, source, watchful)
        source.files["a.txt"] = "v2".encodeToByteArray()
        watchful.held.clear()

        val summary = engine.run(versioned, source, watchful)

        assertEquals(1, summary.versionedFiles)
        assertTrue(
            watchful.held.none { it.startsWith(wattsync.core.sync.SyncPaths.VERSIONS_DIR) || it == "a.txt" },
            "the version is copied through the stream, so the target is never asked for the file: ${watchful.held}",
        )
        val versions = inner.files.filterKeys { it.startsWith(".wattsync-versions/") }
        assertEquals(1, versions.size)
        assertTrue(versions.values.first().contentEquals("v1".encodeToByteArray()), "and the version is the old bytes")
        assertTrue(
            inner.files.keys.none { it.startsWith(".wattsync-tmp-") },
            "the staged version is moved rather than left behind: ${inner.files.keys}",
        )
    }

    /** A backend that records every whole-file read, so "streamed" can be asserted rather than assumed. */
    private class WholeFileWatcher(private val inner: FakeBackend) : wattsync.core.spi.Backend by inner {
        val held = mutableListOf<String>()

        override suspend fun read(path: String): ByteArray {
            held += path
            return inner.read(path)
        }
    }
}
