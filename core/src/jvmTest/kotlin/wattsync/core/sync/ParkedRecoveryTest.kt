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
import wattsync.core.spi.PARKED_SUFFIX
import wattsync.core.spi.parkedPath
import wattsync.core.state.InMemorySyncStateStore
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An overwrite parks the previous version before renaming the new one into place. A crash in that
 * window leaves the file under a hidden parked name; before the recovery step the next two-way run
 * read the file as deleted and propagated that deletion to the other side.
 */
class ParkedRecoveryTest {

    private fun pair(mode: SyncMode, deletions: DeletionPolicy) = SyncPair(
        id = "pair-1",
        name = "test",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        mode = mode,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = deletions,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @Test
    fun twoWayRunRestoresAParkedTargetInsteadOfDeletingTheSource() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        val hasher = MessageDigestHasher()
        val engine = TwoWaySyncEngine(hasher, InMemoryTransferLogStore(), InMemorySyncStateStore())
        val syncPair = pair(SyncMode.TWO_WAY, DeletionPolicy.PROPAGATE)

        source.files["notes.txt"] = "important".encodeToByteArray()
        engine.run(syncPair, source, target)
        assertTrue(target.files.containsKey("notes.txt"))

        val parked = parkedPath("notes.txt")
        target.files[parked] = target.files.remove("notes.txt")!!

        val summary = engine.run(syncPair, source, target)

        assertTrue(source.files.containsKey("notes.txt"), "the source copy must survive the crash window")
        assertTrue(target.files.containsKey("notes.txt"), "the parked copy must be restored to its real name")
        assertFalse(target.files.containsKey(parked), "the parked name must not survive the recovery")
        assertEquals(1, summary.restoredFiles)
        assertEquals(0, summary.deletedFiles)
    }

    @Test
    fun backupRunRestoresAParkedTargetAndKeepsTheFile() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        val engine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore())
        val syncPair = pair(SyncMode.BACKUP, DeletionPolicy.PROPAGATE)

        source.files["photo.jpg"] = "original".encodeToByteArray()
        engine.run(syncPair, source, target)

        val parked = parkedPath("photo.jpg")
        target.files[parked] = target.files.remove("photo.jpg")!!

        val summary = engine.run(syncPair, source, target)

        assertTrue(target.files.containsKey("photo.jpg"))
        assertFalse(target.files.containsKey(parked))
        assertEquals(1, summary.restoredFiles)
        assertEquals("original", target.files["photo.jpg"]!!.decodeToString())
    }

    @Test
    fun aParkedCopyForALiveFileIsLeftAlone() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        val engine = TwoWaySyncEngine(
            MessageDigestHasher(),
            InMemoryTransferLogStore(),
            InMemorySyncStateStore(),
        )
        val syncPair = pair(SyncMode.TWO_WAY, DeletionPolicy.KEEP_ON_TARGET)

        source.files["notes.txt"] = "live".encodeToByteArray()
        engine.run(syncPair, source, target)
        target.files["notes.txt$PARKED_SUFFIX"] = "stale".encodeToByteArray()

        val summary = engine.run(syncPair, source, target)

        assertEquals(0, summary.restoredFiles)
        assertEquals("live", target.files["notes.txt"]!!.decodeToString())
        assertEquals("stale", target.files["notes.txt$PARKED_SUFFIX"]!!.decodeToString())
    }
}
