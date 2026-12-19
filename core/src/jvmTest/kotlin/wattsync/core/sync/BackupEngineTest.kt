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
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.test.FakeBackend
import wattsync.core.test.RecordingBackend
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
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @BeforeTest
    fun setup() {
        logStore = InMemoryTransferLogStore()
        source = FakeBackend()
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
    fun anUnchangedFileIsNotUploadedAgain() = runTest {
        val recording = RecordingBackend()
        source.files["photo.jpg"] = ByteArray(300_000) { 7 }

        engine.run(pair, source, recording)
        val firstRunBytes = recording.bytesWritten
        recording.clearCounters()

        val secondRun = engine.run(pair, source, recording)

        assertEquals(1, secondRun.skippedFiles)
        assertEquals(0, secondRun.uploadedFiles)
        assertEquals(0L, recording.bytesWritten, "an unchanged file must not be uploaded again")
        assertEquals(0, recording.writesOpened)
        assertEquals(300_000L, firstRunBytes)
    }

    @Test
    fun aChangedFileOfTheSameSizeIsUploadedAgain() = runTest {
        val recording = RecordingBackend()
        source.files["notes.txt"] = "version one".encodeToByteArray()
        engine.run(pair, source, recording)
        recording.clearCounters()

        source.files["notes.txt"] = "version two".encodeToByteArray()
        val secondRun = engine.run(pair, source, recording)

        assertEquals(1, secondRun.uploadedFiles)
        assertEquals(0, secondRun.skippedFiles)
        assertEquals("version two", recording.inner.files["notes.txt"]!!.decodeToString())
    }

    @Test
    fun versionedPolicyOnlySavesAVersionWhenTheFileChanges() = runTest {
        val versioned = pair.copy(deletionPolicy = DeletionPolicy.VERSIONED)
        val recording = RecordingBackend()
        source.files["doc.txt"] = "one".encodeToByteArray()
        engine.run(versioned, source, recording)
        recording.clearCounters()

        val unchanged = engine.run(versioned, source, recording)

        assertEquals(0, unchanged.versionedFiles, "an unchanged file must not create a new version")
        assertEquals(0, recording.duplicates)

        source.files["doc.txt"] = "two".encodeToByteArray()
        val changed = engine.run(versioned, source, recording)

        assertEquals(1, changed.versionedFiles)
        assertEquals(1, recording.duplicates)
        assertEquals(
            1,
            recording.inner.files.keys.count { it.startsWith(BackupEngine.VERSIONS_DIR) },
        )
    }
}
