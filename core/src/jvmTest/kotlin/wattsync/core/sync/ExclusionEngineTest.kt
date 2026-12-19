package wattsync.core.sync

import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.test.FakeBackend
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExclusionEngineTest {

    private lateinit var logStore: InMemoryTransferLogStore
    private lateinit var source: FakeBackend
    private lateinit var target: FakeBackend
    private lateinit var engine: BackupEngine

    private val basePair = SyncPair(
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
    fun excludedFilesAreNotUploaded() = runTest {
        val pair = basePair.copy(exclusions = listOf("*.tmp"))
        source.files["keep.txt"] = "keep".encodeToByteArray()
        source.files["skip.tmp"] = "skip".encodeToByteArray()

        val summary = engine.run(pair, source, target)

        assertEquals(1, summary.uploadedFiles)
        assertTrue(target.files.containsKey("keep.txt"))
        assertFalse(target.files.containsKey("skip.tmp"))
    }

    @Test
    fun excludedDirectoriesAreNotUploaded() = runTest {
        val pair = basePair.copy(exclusions = listOf("build/**"))
        source.files["src/main.kt"] = "code".encodeToByteArray()
        source.files["build/output.bin"] = "binary".encodeToByteArray()

        val summary = engine.run(pair, source, target)

        assertEquals(1, summary.uploadedFiles)
        assertTrue(target.files.containsKey("src/main.kt"))
        assertFalse(target.files.containsKey("build/output.bin"))
    }

    @Test
    fun excludedFilesOnTargetAreNotDeleted() = runTest {
        val pair = basePair.copy(
            deletionPolicy = DeletionPolicy.PROPAGATE,
            exclusions = listOf("*.tmp"),
        )
        source.files["keep.txt"] = "keep".encodeToByteArray()
        engine.run(pair, source, target)

        target.files["cache.tmp"] = "cached".encodeToByteArray()
        source.files.remove("keep.txt")
        source.files["new.txt"] = "new".encodeToByteArray()

        val summary = engine.run(pair, source, target)

        assertTrue(target.files.containsKey("cache.tmp"))
    }

    @Test
    fun noExclusionsSyncsEverything() = runTest {
        source.files["a.txt"] = "a".encodeToByteArray()
        source.files["b.tmp"] = "b".encodeToByteArray()

        val summary = engine.run(basePair, source, target)

        assertEquals(2, summary.uploadedFiles)
        assertTrue(target.files.containsKey("a.txt"))
        assertTrue(target.files.containsKey("b.tmp"))
    }

    @Test
    fun aFolderNameExcludesItsContentsOnBothSides() = runTest {
        val pair = basePair.copy(deletionPolicy = DeletionPolicy.PROPAGATE, exclusions = listOf("cache"))
        source.files["keep.txt"] = "keep".encodeToByteArray()
        source.files["cache/blob.bin"] = "blob".encodeToByteArray()
        source.files["app/cache/nested.bin"] = "nested".encodeToByteArray()

        val summary = engine.run(pair, source, target)

        assertEquals(1, summary.uploadedFiles)
        assertTrue(target.files.containsKey("keep.txt"))
        assertFalse(target.files.containsKey("cache/blob.bin"))
        assertFalse(target.files.containsKey("app/cache/nested.bin"))
    }

    @Test
    fun anExcludedFolderOnTheTargetIsNotDeleted() = runTest {
        val pair = basePair.copy(deletionPolicy = DeletionPolicy.PROPAGATE, exclusions = listOf("cache"))
        source.files["keep.txt"] = "keep".encodeToByteArray()
        engine.run(pair, source, target)
        target.files["cache/remote.bin"] = "remote".encodeToByteArray()

        val summary = engine.run(pair, source, target)

        assertTrue(target.files.containsKey("cache/remote.bin"))
        assertEquals(0, summary.deletedFiles)
    }
}
