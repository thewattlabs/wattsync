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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression tests for the data-loss paths found in review: an incomplete scan must never be
 * interpreted as "everything was deleted".
 */
class DeletionSafetyTest {

    private lateinit var logStore: InMemoryTransferLogStore
    private lateinit var stateStore: InMemorySyncStateStore
    private lateinit var source: FakeBackend
    private lateinit var target: FakeBackend
    private lateinit var engine: TwoWaySyncEngine

    private val pair = SyncPair(
        id = "pair-safety",
        name = "safety",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        mode = SyncMode.TWO_WAY,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @BeforeTest
    fun setup() {
        logStore = InMemoryTransferLogStore()
        stateStore = InMemorySyncStateStore()
        source = FakeBackend()
        target = FakeBackend()
        engine = TwoWaySyncEngine(MessageDigestHasher(), logStore, stateStore)
    }

    @Test
    fun sourceListingFailureAbortsInsteadOfDeletingTheTarget() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        engine.run(pair, source, target)
        assertEquals(2, target.files.size)

        source.failListFor = ""
        assertFailsWith<DeletionSafetyException> { engine.run(pair, source, target) }

        assertTrue(target.files.containsKey("a.txt"))
        assertTrue(target.files.containsKey("b.txt"))
    }

    @Test
    fun targetListingFailureAbortsInsteadOfDeletingTheSource() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)

        target.failListFor = ""
        assertFailsWith<DeletionSafetyException> { engine.run(pair, source, target) }

        assertTrue(source.files.containsKey("a.txt"))
    }

    @Test
    fun unreadableSourceFileIsSkippedInsteadOfDeletingItsTargetCopy() = runTest {
        source.files["a.txt"] = "v1".encodeToByteArray()
        engine.run(pair, source, target)
        assertTrue(target.files.containsKey("a.txt"))

        source.files["a.txt"] = "v2".encodeToByteArray()
        source.failReadsFor = "a.txt"
        val summary = engine.run(pair, source, target)

        assertEquals(1, summary.failedFiles)
        assertTrue(target.files.containsKey("a.txt"), "an unreadable file must not delete the peer copy")
        assertTrue(target.files["a.txt"]!!.contentEquals("v1".encodeToByteArray()))
    }

    @Test
    fun backupSourceListingFailureWipesNothing() = runTest {
        val backupPair = pair.copy(mode = SyncMode.BACKUP, deletionPolicy = DeletionPolicy.PROPAGATE)
        val backupEngine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore())
        source.files["a.txt"] = "hello".encodeToByteArray()
        backupEngine.run(backupPair, source, target)
        assertTrue(target.files.containsKey("a.txt"))

        source.failListFor = ""
        assertFailsWith<DeletionSafetyException> { backupEngine.run(backupPair, source, target) }

        assertTrue(target.files.containsKey("a.txt"))
    }

    @Test
    fun backupEmptySourceListingDoesNotWipeTheTarget() = runTest {
        val backupPair = pair.copy(mode = SyncMode.BACKUP, deletionPolicy = DeletionPolicy.PROPAGATE)
        val backupEngine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore())
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["b.txt"] = "bye".encodeToByteArray()
        backupEngine.run(backupPair, source, target)
        assertEquals(2, target.files.size)

        val emptySource = FakeBackend()
        assertFailsWith<DeletionSafetyException> { backupEngine.run(backupPair, emptySource, target) }

        assertEquals(2, target.files.size)
    }

    @Test
    fun massDeletionIsRefusedUnlessExplicitlyAllowed() = runTest {
        repeat(12) { index -> source.files["file-$index.txt"] = "content $index".encodeToByteArray() }
        engine.run(pair, source, target)
        assertEquals(12, target.files.size)

        repeat(12) { index -> source.files.remove("file-$index.txt") }
        assertFailsWith<DeletionSafetyException> { engine.run(pair, source, target) }
        assertEquals(12, target.files.size)

        val allowed = pair.copy(allowMassDeletion = true)
        val summary = engine.run(allowed, source, target)
        assertEquals(12, summary.deletedFiles)
        assertEquals(0, target.files.size)
    }

    @Test
    fun smallDeletionsStillPropagate() = runTest {
        source.files["a.txt"] = "a".encodeToByteArray()
        source.files["b.txt"] = "b".encodeToByteArray()
        engine.run(pair, source, target)

        source.files.remove("a.txt")
        val summary = engine.run(pair, source, target)

        assertEquals(1, summary.deletedFiles)
        assertTrue(target.files.containsKey("b.txt"))
        assertFalse(target.files.containsKey("a.txt"))
    }

    @Test
    fun emptyingASmallSideNeedsTheOptIn() = runTest {
        repeat(4) { index -> source.files["file-$index.txt"] = "content $index".encodeToByteArray() }
        engine.run(pair, source, target)
        assertEquals(4, target.files.size)

        repeat(4) { index -> source.files.remove("file-$index.txt") }
        assertFailsWith<DeletionSafetyException> { engine.run(pair, source, target) }
        assertEquals(4, target.files.size, "an emptied side must survive the refusal intact")

        val summary = engine.run(pair.copy(allowMassDeletion = true), source, target)
        assertEquals(4, summary.deletedFiles)
        assertEquals(0, target.files.size)
    }

    @Test
    fun deletingTheOnlyFileStillPropagates() = runTest {
        source.files["only.txt"] = "only".encodeToByteArray()
        engine.run(pair, source, target)

        source.files.remove("only.txt")
        val summary = engine.run(pair, source, target)

        assertEquals(1, summary.deletedFiles)
        assertFalse(target.files.containsKey("only.txt"))
    }

    @Test
    fun emptyingASideIsRefusedBelowTheAbsoluteFloor() {
        assertFailsWith<DeletionSafetyException> {
            DeletionSafety.requirePlausiblePlan("target", deleted = 2, surviving = 0, allowMassDeletion = false)
        }
        assertFailsWith<DeletionSafetyException> {
            DeletionSafety.requirePlausiblePlan("target", deleted = 4, surviving = 0, allowMassDeletion = false)
        }
    }

    @Test
    fun aSingleFileIsNeverTreatedAsAnEmptying() {
        DeletionSafety.requirePlausiblePlan("target", deleted = 1, surviving = 0, allowMassDeletion = false)
    }

    @Test
    fun mostOfALargeSideIsRefused() {
        assertFailsWith<DeletionSafetyException> {
            DeletionSafety.requirePlausiblePlan("target", deleted = 6, surviving = 2, allowMassDeletion = false)
        }
    }

    @Test
    fun aSmallFractionOfALargeSideIsAllowed() {
        DeletionSafety.requirePlausiblePlan("target", deleted = 6, surviving = 34, allowMassDeletion = false)
    }

    @Test
    fun aPartialDeletionOfASmallSideIsStillAllowed() {
        DeletionSafety.requirePlausiblePlan("target", deleted = 3, surviving = 1, allowMassDeletion = false)
    }

    @Test
    fun noDeletionsAreAlwaysAllowed() {
        DeletionSafety.requirePlausiblePlan("target", deleted = 0, surviving = 0, allowMassDeletion = false)
    }

    @Test
    fun scanFailuresDoNotEmitDeleteLogEntries() = runTest {
        source.files["a.txt"] = "hello".encodeToByteArray()
        engine.run(pair, source, target)
        source.failListFor = ""

        assertFailsWith<DeletionSafetyException> { engine.run(pair, source, target) }

        val deletes = logStore.entriesForPair(pair.id).filter { it.direction == TransferDirection.DELETE }
        assertTrue(deletes.isEmpty(), "an aborted run must not log or perform deletions")
        assertTrue(
            logStore.entriesForPair(pair.id).any {
                it.direction == TransferDirection.SKIP && it.result == TransferResult.FAILED
            },
            "the aborted scan must be logged",
        )
    }
}
