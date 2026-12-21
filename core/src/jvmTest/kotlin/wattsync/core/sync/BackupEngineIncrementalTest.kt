package wattsync.core.sync

import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
import wattsync.core.spi.NotFoundException
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.state.PairSide
import wattsync.core.test.FakeBackend

/**
 * A backup run that asks the source what changed instead of walking it.
 *
 * The three outcomes the contract allows are each measured here: no cursor scans, a cursor that the service
 * accepts means the run issues **no** listing at all, and a cursor the service refuses — or a page that does
 * not cover the whole tree — costs exactly one scan and nothing else.
 */
class BackupEngineIncrementalTest {

    private lateinit var logStore: InMemoryTransferLogStore
    private lateinit var source: FakeBackend
    private lateinit var target: FakeBackend
    private lateinit var cursors: InMemoryChangeCursorStore
    private lateinit var engine: BackupEngine

    private fun pair(deletionPolicy: DeletionPolicy = DeletionPolicy.PROPAGATE) = SyncPair(
        id = "pair-1",
        name = "test",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = deletionPolicy,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @BeforeTest
    fun setup() {
        logStore = InMemoryTransferLogStore()
        source = FakeBackend()
        target = FakeBackend()
        cursors = InMemoryChangeCursorStore()
        engine = BackupEngine(MessageDigestHasher(), logStore, cursors = cursors)
    }

    @Test
    fun theFirstRunScansAndRemembersWhereTheFeedStands() = runTest {
        source.write("a.txt", "one".encodeToByteArray())

        engine.run(pair(), source, target)

        assertEquals(1, source.listCalls, "the first run has no cursor, so it has to scan")
        assertEquals(1, target.listCalls)
        assertEquals("1", cursors.cursor("pair-1", PairSide.SOURCE), "the run did not keep the feed's cursor")
    }

    @Test
    fun aSecondRunWithACursorIssuesNoListingAtAll() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        engine.run(pair(), source, target)
        val sourceListsAfterFirstRun = source.listCalls
        val targetListsAfterFirstRun = target.listCalls

        source.write("b.txt", "two".encodeToByteArray())
        val summary = engine.run(pair(), source, target)

        assertEquals(sourceListsAfterFirstRun, source.listCalls, "an incremental run listed the source")
        assertEquals(targetListsAfterFirstRun, target.listCalls, "an incremental run listed the target")
        assertEquals(1, summary.uploadedFiles)
        assertContentEquals("two".encodeToByteArray(), target.read("b.txt"))
        assertEquals("2", cursors.cursor("pair-1", PairSide.SOURCE))
    }

    @Test
    fun anIncrementalRunSkipsAFileTheFeedReportedButThatDidNotChange() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        engine.run(pair(), source, target)

        source.write("a.txt", "one".encodeToByteArray())
        val summary = engine.run(pair(), source, target)

        assertEquals(0, summary.uploadedFiles, "an unchanged file was uploaded again")
        assertEquals(1, summary.skippedFiles)
    }

    @Test
    fun aCursorTheFeedRefusesCostsExactlyOneScan() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        engine.run(pair(), source, target)
        val listsBefore = source.listCalls
        cursors.put("pair-1", PairSide.SOURCE, "a-cursor-this-feed-never-issued")

        engine.run(pair(), source, target)

        assertEquals(listsBefore + 1, source.listCalls, "a refused cursor did not fall back to exactly one scan")
        assertEquals(
            "1",
            cursors.cursor("pair-1", PairSide.SOURCE),
            "the refused cursor was not replaced with a fresh one after the scan",
        )
    }

    @Test
    fun aPageThatDoesNotCoverTheWholeTreeFallsBackToAScan() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        engine.run(pair(), source, target)
        val listsBefore = source.listCalls

        source.write("b.txt", "two".encodeToByteArray())
        source.write("c.txt", "three".encodeToByteArray())
        source.feed.pageSize = 1

        val summary = engine.run(pair(), source, target)

        assertEquals(listsBefore + 1, source.listCalls, "a partial page was trusted instead of scanned")
        assertEquals(3, summary.scannedFiles, "the scan did not see every source file")
        assertContentEquals("two".encodeToByteArray(), target.read("b.txt"))
        assertContentEquals("three".encodeToByteArray(), target.read("c.txt"))
    }

    @Test
    fun aDeletionInACompletePageDeletesOnTheTargetWithoutScanning() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        source.write("b.txt", "two".encodeToByteArray())
        engine.run(pair(), source, target)
        val listsBefore = source.listCalls

        source.delete("a.txt", recursive = false)
        val summary = engine.run(pair(), source, target)

        assertEquals(listsBefore, source.listCalls, "a deletion from a complete page caused a scan")
        assertEquals(1, summary.deletedFiles)
        assertFailsWith<NotFoundException> { target.read("a.txt") }
        assertContentEquals("two".encodeToByteArray(), target.read("b.txt"))
    }

    @Test
    fun aMoveWithinTheRootIsARenameRatherThanACopyAndADeletion() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        engine.run(pair(), source, target)

        source.move("a.txt", "renamed.txt")
        val summary = engine.run(pair(), source, target)

        assertEquals(1, summary.uploadedFiles)
        assertEquals(1, summary.deletedFiles)
        assertContentEquals("one".encodeToByteArray(), target.read("renamed.txt"))
        assertFailsWith<NotFoundException> { target.read("a.txt") }
    }

    @Test
    fun anIncrementalRunStillRefusesAPlanThatWouldEmptyTheTarget() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        source.write("b.txt", "two".encodeToByteArray())
        engine.run(pair(), source, target)

        source.delete("a.txt", recursive = false)
        source.delete("b.txt", recursive = false)

        assertFailsWith<DeletionSafetyException> { engine.run(pair(), source, target) }
        assertContentEquals("one".encodeToByteArray(), target.read("a.txt"))
    }

    /** A backend whose service cannot say what changed, which is every backend except the fake today. */
    @Test
    fun aRunThatCouldNotApplyAChangeScansAgainNextTime() = runTest {
        source.write("a.txt", "one".encodeToByteArray())
        engine.run(pair(), source, target)
        val sourceListsAfterFirstRun = source.listCalls

        target.failWritesFor = SyncPaths.tempPath("b.txt")
        source.write("b.txt", "two".encodeToByteArray())
        val failed = engine.run(pair(), source, target)

        assertEquals(1, failed.failedFiles, "the injected write failure did not reach the summary")
        assertEquals(sourceListsAfterFirstRun, source.listCalls, "the run should still have used the feed")
        assertNull(
            cursors.cursor("pair-1", PairSide.SOURCE),
            "a run that failed to apply a change advanced the cursor, so the change is never offered again",
        )

        target.failWritesFor = null
        val recovered = engine.run(pair(), source, target)

        assertEquals(sourceListsAfterFirstRun + 1, source.listCalls, "the run after a failure has to scan")
        assertEquals(0, recovered.failedFiles)
        assertEquals("two".encodeToByteArray().decodeToString(), target.files["b.txt"]?.decodeToString())
        assertEquals("2", cursors.cursor("pair-1", PairSide.SOURCE))
    }

    private class NoFeedBackend(val inner: FakeBackend) : Backend by inner {
        override val changeFeed: ChangeFeed? get() = null
    }

    @Test
    fun aPairWithoutAFeedStillScansAndKeepsNoCursor() = runTest {
        val plain = NoFeedBackend(FakeBackend())
        (plain.inner).write("a.txt", "one".encodeToByteArray())

        engine.run(pair(), plain, target)

        assertEquals(1, plain.inner.listCalls)
        assertNull(cursors.cursor("pair-1", PairSide.SOURCE))
    }
}
