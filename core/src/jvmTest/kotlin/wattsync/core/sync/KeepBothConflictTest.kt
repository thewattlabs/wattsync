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
import wattsync.core.state.InMemorySyncStateStore
import wattsync.core.test.FakeBackend
import wattsync.core.test.SingleTransferBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `KEEP_BOTH` saves the target version next to the file before the source version replaces it.
 * Saving it by streaming from the target into the target needs two transfers on one backend, which
 * SFTP cannot do, so the copy goes through [wattsync.core.spi.Backend.duplicate].
 */
class KeepBothConflictTest {

    @Test
    fun keepBothResolvesAConflictOnABackendWithOneTransferAtATime() = runTest {
        val source = FakeBackend()
        val target = SingleTransferBackend()
        val logStore = InMemoryTransferLogStore()
        val engine = TwoWaySyncEngine(
            MessageDigestHasher(),
            logStore,
            InMemorySyncStateStore(),
        )
        val pair = SyncPair(
            id = "pair-1",
            name = "test",
            source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
            target = EndpointRef(BackendType.SFTP, "sftp", "", SideEncryption.PLAIN),
            mode = SyncMode.TWO_WAY,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            deletionPolicy = DeletionPolicy.PROPAGATE,
            passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
            schedule = null,
            createdAt = Clock.System.now(),
        )
        source.files["doc.txt"] = "source edit".encodeToByteArray()
        source.mtimes["doc.txt"] = 1_000
        target.files["doc.txt"] = "target edit".encodeToByteArray()

        val summary = engine.run(pair, source, target)

        val conflict = target.files.keys.firstOrNull { it.contains(".conflict-") }
        assertTrue(conflict != null, "the target version must be saved as a conflict copy")
        assertEquals("target edit", target.files[conflict]!!.decodeToString())
        assertEquals("source edit", target.files["doc.txt"]!!.decodeToString())
        assertEquals(1, target.duplicateCalls)
        assertEquals(1, summary.uploadedFiles)
        assertEquals(0, summary.failedFiles)
        assertTrue(
            logStore.entriesForPair("pair-1").none {
                it.direction == TransferDirection.CONFLICT && it.result == TransferResult.FAILED
            },
        )
    }
}
