package wattsync.core.mega

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.local.NioLocalBackend
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.ChangeFeed
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.sync.BackupEngine
import wattsync.core.test.FakeMegaGateway

/**
 * MEGA's `sc` sequence number as a change feed, and what it costs a run.
 *
 * The two numbers that matter are on the gateway: how many `fetchNodes` and how many listings a run asked for. An
 * unchanged `sc` is meant to produce zero of each — that single case is the whole of #122's win — and a moved one is
 * meant to produce exactly one scan.
 */
class MegaFeedTest {

    private val gateway = FakeMegaGateway()

    @AfterTest
    fun tearDown() {
        runBlocking { gateway.close() }
    }

    private fun feed(accountId: String = ACCOUNT): ChangeFeed =
        assertNotNull(MegaBackend(gateway, accountId = accountId).changeFeed)

    @Test
    fun anUnchangedSequenceNumberIsAnEmptyCompletePageThatCostsNothing() = runTest {
        gateway.files["report.txt"] = "hello".encodeToByteArray()
        gateway.connect()
        val connectsBefore = gateway.connectCalls
        val listingsBefore = gateway.childrenCalls

        val cursor = feed().latestCursor()
        val page = feed().changes(cursor)

        assertEquals(emptyList(), page.changes)
        assertTrue(page.complete, "an unchanged sc is the one case completeness can be claimed without a listing")
        assertEquals(cursor, page.cursor, "nothing changed, so the cursor is the one we were given")
        assertEquals(connectsBefore, gateway.connectCalls, "a run with nothing to do must not fetch the tree")
        assertEquals(listingsBefore, gateway.childrenCalls, "a run with nothing to do must not walk the tree")
    }

    @Test
    fun aMovedSequenceNumberIsAnIncompletePageRatherThanAGuess() = runTest {
        gateway.connect()
        val cursor = feed().latestCursor()

        gateway.changeElsewhere()
        val page = feed().changes(cursor)

        assertEquals(emptyList(), page.changes, "`sc` says something changed, never what")
        assertFalse(page.complete, "a page that cannot say what changed must not let a deletion be derived from it")
    }

    @Test
    fun aCursorFromAnotherAccountIsRefusedRatherThanCompared() = runTest {
        gateway.connect()
        val theirs = feed(accountId = "someone-else@example.com").latestCursor()

        val failure = assertFailsWith<MegaCursorInvalid> { feed().changes(theirs) }

        assertTrue(failure.message.orEmpty().contains("another MEGA account"))
    }

    @Test
    fun aCursorThisClientDidNotWriteIsRefused() = runTest {
        assertFailsWith<MegaCursorInvalid> { feed().changes("1") }
        assertFailsWith<MegaCursorInvalid> { feed().changes("mega1:me@example.com:not-a-number") }
        assertFailsWith<MegaCursorInvalid> { feed().changes("mega1::7") }
    }

    @Test
    fun aBuildThatCannotReadTheSequenceNumberScansRatherThanClaimingNothingChanged() = runTest {
        gateway.files["keep.txt"] = "hello".encodeToByteArray()
        gateway.connect()
        val targetRoot = Files.createTempDirectory("wattsync-mega-feed-unknown").toFile()
        try {
            val local = NioLocalBackend(targetRoot)
            val cursors = InMemoryChangeCursorStore()
            val engine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore(), cursors = cursors)
            val pair = megaToLocalPair()
            assertEquals(1, engine.run(pair, MegaBackend(gateway, accountId = ACCOUNT), local).uploadedFiles)

            gateway.unavailableSequence = true
            val cursor = feed().latestCursor()
            val page = feed().changes(cursor)
            assertFalse(page.complete, "a counter it cannot read is not a counter that did not move")
            assertEquals(emptyList(), page.changes)

            gateway.upload("added.txt", "more".encodeToByteArray())
            val listingsBefore = gateway.childrenCalls
            val run = engine.run(pair, MegaBackend(gateway, accountId = ACCOUNT), local)

            assertEquals(1, run.uploadedFiles, "an unreadable counter has to end in the scan that finds the file")
            assertTrue(gateway.childrenCalls > listingsBefore)
            assertEquals("more", File(targetRoot, "added.txt").readText())
        } finally {
            targetRoot.deleteRecursively()
        }
    }

    @Test
    fun aPairRootedInsideSomebodyElsesShareHasNoFeed() = runTest {
        gateway.share(owner = "owner", name = "shared")

        assertNull(
            MegaBackend(gateway, rootPath = "in-shares/owner/shared", accountId = ACCOUNT).changeFeed,
            "sc counts this account's tree, so it cannot answer for a folder another account owns",
        )
    }

    @Test
    fun aRunWithNothingToDoFetchesNoTreeAndWalksNothing() = runTest {
        gateway.files["keep.txt"] = "hello".encodeToByteArray()
        gateway.connect()
        val targetRoot = Files.createTempDirectory("wattsync-mega-feed").toFile()
        try {
            val local = NioLocalBackend(targetRoot)
            val cursors = InMemoryChangeCursorStore()
            val engine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore(), cursors = cursors)
            val pair = megaToLocalPair()

            val first = engine.run(pair, MegaBackend(gateway, accountId = ACCOUNT), local)
            assertEquals(1, first.uploadedFiles)

            val connectsBefore = gateway.connectCalls
            val listingsBefore = gateway.childrenCalls
            val second = engine.run(pair, MegaBackend(gateway, accountId = ACCOUNT), local)

            assertEquals(0, second.uploadedFiles)
            assertEquals(
                connectsBefore,
                gateway.connectCalls,
                "an unchanged sc is supposed to save the fetchNodes, which is the whole of this issue",
            )
            assertEquals(
                listingsBefore,
                gateway.childrenCalls,
                "and the walk too: the page said nothing changed, so nothing was listed",
            )
        } finally {
            targetRoot.deleteRecursively()
        }
    }

    @Test
    fun aRunAfterSomethingChangedOutsideThisPairScansOnceAndCopiesWhatItFinds() = runTest {
        gateway.files["keep.txt"] = "hello".encodeToByteArray()
        gateway.connect()
        val targetRoot = Files.createTempDirectory("wattsync-mega-feed-changed").toFile()
        try {
            val local = NioLocalBackend(targetRoot)
            val cursors = InMemoryChangeCursorStore()
            val engine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore(), cursors = cursors)
            val pair = megaToLocalPair()
            engine.run(pair, MegaBackend(gateway, accountId = ACCOUNT), local)

            gateway.upload("added.txt", "more".encodeToByteArray())
            val connectsBefore = gateway.connectCalls
            val listingsBefore = gateway.childrenCalls
            val second = engine.run(pair, MegaBackend(gateway, accountId = ACCOUNT), local)

            assertEquals(1, second.uploadedFiles, "the moved sc has to end in a scan that finds the new file")
            assertEquals(1, gateway.connectCalls - connectsBefore, "exactly one fetchNodes for the reconciliation")
            assertTrue(gateway.childrenCalls > listingsBefore, "and one walk of the tree")
            assertEquals("more", File(targetRoot, "added.txt").readText())
        } finally {
            targetRoot.deleteRecursively()
        }
    }

    private fun megaToLocalPair(): SyncPair = SyncPair(
        id = "mega-feed-pair",
        name = "mega feed",
        source = EndpointRef(BackendType.MEGA_IO, ACCOUNT, "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    private companion object {
        const val ACCOUNT = "me@example.com"
    }
}
