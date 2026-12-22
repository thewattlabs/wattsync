package wattsync.core.sync

import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
import wattsync.core.spi.Backend
import wattsync.core.spi.ChangeFeed
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.state.InMemorySyncStateStore
import wattsync.core.state.PairSide
import wattsync.core.test.FakeBackend

/**
 * A two-way run that decides from both sides' feeds instead of walking them.
 *
 * Two sides make this harder than a backup, and the cases here are the ones that decide whether it is safe:
 * both sides have to answer or the run scans, a page that covers only part of its side is refused, a path
 * neither side mentions is left alone, and a run that could not apply something does not advance a cursor.
 */
class TwoWaySyncEngineIncrementalTest {

    private lateinit var logStore: InMemoryTransferLogStore
    private lateinit var stateStore: InMemorySyncStateStore
    private lateinit var source: FakeBackend
    private lateinit var target: FakeBackend
    private lateinit var cursors: InMemoryChangeCursorStore
    private lateinit var engine: TwoWaySyncEngine

    private fun pair(
        deletionPolicy: DeletionPolicy = DeletionPolicy.PROPAGATE,
        conflictPolicy: ConflictPolicy = ConflictPolicy.SOURCE_WINS,
    ) = SyncPair(
        id = "pair-1",
        name = "test",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.LOCAL, "remote", "", SideEncryption.PLAIN),
        mode = SyncMode.TWO_WAY,
        conflictPolicy = conflictPolicy,
        deletionPolicy = deletionPolicy,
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
        cursors = InMemoryChangeCursorStore()
        engine = TwoWaySyncEngine(MessageDigestHasher(), logStore, stateStore, cursors = cursors)
    }

    private fun bytes(value: String) = value.encodeToByteArray()

    @Test
    fun theFirstRunScansBothSidesAndRemembersBothCursors() = runTest {
        source.write("a.txt", bytes("one"))

        engine.run(pair(), source, target)

        assertEquals(1, source.listCalls, "the first run has no cursor, so it has to scan")
        assertEquals(1, target.listCalls)
        assertEquals("1", cursors.cursor("pair-1", PairSide.SOURCE), "one write on the source is one event")
        assertNotNull(
            cursors.cursor("pair-1", PairSide.TARGET),
            "the side the run copied to has a position too",
        )
    }

    @Test
    fun aSecondRunUploadsOneChangeAndListsNeitherSide() = runTest {
        engine.run(pair(), source, target)
        val sourceLists = source.listCalls
        val targetLists = target.listCalls

        source.write("b.txt", bytes("two"))
        val summary = engine.run(pair(), source, target)

        assertEquals(sourceLists, source.listCalls, "an incremental run must not list the source")
        assertEquals(targetLists, target.listCalls, "nor the target")
        assertEquals(1, summary.uploadedFiles)
        assertEquals("two", target.files["b.txt"]?.decodeToString())
    }

    @Test
    fun aChangeOnTheTargetSideComesDownWithoutScanning() = runTest {
        engine.run(pair(), source, target)
        val sourceLists = source.listCalls
        val targetLists = target.listCalls

        target.write("from-target.txt", bytes("theirs"))
        val summary = engine.run(pair(), source, target)

        assertEquals(sourceLists, source.listCalls)
        assertEquals(targetLists, target.listCalls)
        assertEquals(1, summary.downloadedFiles)
        assertEquals("theirs", source.files["from-target.txt"]?.decodeToString())
    }

    @Test
    fun aDeletionOnOneSidePropagatesWithoutScanning() = runTest {
        source.write("a.txt", bytes("one"))
        source.write("b.txt", bytes("two"))
        engine.run(pair(), source, target)
        val sourceLists = source.listCalls
        val targetLists = target.listCalls

        source.delete("b.txt", recursive = false)
        val summary = engine.run(pair(), source, target)

        assertEquals(sourceLists, source.listCalls)
        assertEquals(targetLists, target.listCalls)
        assertEquals(1, summary.deletedFiles)
        assertNull(target.files["b.txt"], "the deletion did not reach the target")
        assertEquals("one", target.files["a.txt"]?.decodeToString(), "the untouched file must stay")
    }

    @Test
    fun aChangeOnBothSidesIsOneConflictThePolicyResolves() = runTest {
        source.write("a.txt", bytes("v1"))
        engine.run(pair(), source, target)

        source.write("a.txt", bytes("v2-source"))
        target.write("a.txt", bytes("v2-target"))
        val summary = engine.run(pair(), source, target)

        assertEquals(1, summary.conflictFiles)
        assertEquals(1, summary.uploadedFiles, "source wins, so the source version is the one that travels")
        assertEquals("v2-source", target.files["a.txt"]?.decodeToString())
    }

    @Test
    fun anUpdateThatChangedNothingIsNotCopiedAgain() = runTest {
        source.write("a.txt", bytes("one"))
        engine.run(pair(), source, target)

        source.write("a.txt", bytes("one"))
        val summary = engine.run(pair(), source, target)

        assertEquals(0, summary.uploadedFiles)
        assertEquals(0, summary.downloadedFiles)
        assertEquals(1, summary.unchangedFiles)
    }

    @Test
    fun aPageThatDoesNotCoverItsSideFallsBackToAScan() = runTest {
        source.feed.pageSize = 1
        source.write("a.txt", bytes("one"))
        source.write("b.txt", bytes("two"))
        engine.run(pair(), source, target)
        val sourceLists = source.listCalls

        source.write("c.txt", bytes("three"))
        source.write("d.txt", bytes("four"))
        val summary = engine.run(pair(), source, target)

        assertEquals(sourceLists + 1, source.listCalls, "a partial page costs exactly one scan")
        assertEquals("three", target.files["c.txt"]?.decodeToString())
        assertEquals("four", target.files["d.txt"]?.decodeToString())
        assertEquals(2, summary.uploadedFiles)
    }

    @Test
    fun aCursorTheFeedRefusesFallsBackToAScan() = runTest {
        source.write("a.txt", bytes("one"))
        engine.run(pair(), source, target)
        val sourceLists = source.listCalls

        cursors.put("pair-1", PairSide.SOURCE, "97")
        source.write("b.txt", bytes("two"))
        engine.run(pair(), source, target)

        assertEquals(sourceLists + 1, source.listCalls)
        assertEquals("two", target.files["b.txt"]?.decodeToString())
    }

    @Test
    fun aBackendWithoutAFeedScansAndKeepsNoCursor() = runTest {
        val plain = NoFeedBackend(FakeBackend())
        plain.inner.write("a.txt", bytes("one"))

        engine.run(pair(), plain, target)

        assertEquals(1, plain.inner.listCalls)
        assertNull(cursors.cursor("pair-1", PairSide.SOURCE), "a backend without a feed has no cursor to keep")
    }

    @Test
    fun aRunThatCouldNotApplyAChangeForgetsBothCursors() = runTest {
        source.write("a.txt", bytes("one"))
        engine.run(pair(), source, target)

        target.failWritesFor = SyncPaths.tempPath("b.txt")
        source.write("b.txt", bytes("two"))
        val failed = engine.run(pair(), source, target)

        assertEquals(1, failed.failedFiles)
        assertNull(cursors.cursor("pair-1", PairSide.SOURCE), "the source cursor advanced past a change")
        assertNull(cursors.cursor("pair-1", PairSide.TARGET))

        target.failWritesFor = null
        val recovered = engine.run(pair(), source, target)

        assertEquals(0, recovered.failedFiles)
        assertEquals("two", target.files["b.txt"]?.decodeToString())
    }

    private class NoFeedBackend(val inner: FakeBackend) : Backend by inner {
        override val changeFeed: ChangeFeed? get() = null
    }
}
