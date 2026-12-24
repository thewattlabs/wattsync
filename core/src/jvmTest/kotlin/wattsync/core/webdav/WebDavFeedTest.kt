package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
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
import wattsync.core.spi.Change
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.state.PairSide
import wattsync.core.sync.BackupEngine

/**
 * WebDAV as a [wattsync.core.spi.ChangeFeed], in both tiers and in the cases where neither can answer.
 *
 * The request counters here are the point of the exercise: the issue behind this is a run that issues one `PROPFIND`
 * per directory to discover that nothing changed, so "how many requests did the delta cost" is measured rather than
 * described.
 */
class WebDavFeedTest {

    private lateinit var server: MockWebDavServer
    private lateinit var client: HttpClient
    private lateinit var dav: WebDavBackend

    @BeforeTest
    fun setup() {
        server = MockWebDavServer()
        client = HttpClient(CIO)
        dav = open()
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    private fun open(): WebDavBackend = WebDavBackend(
        client,
        "http://127.0.0.1:${server.port}/dav",
        allowInsecureConnection = true,
        retrySleep = { },
    )

    private fun feed(): wattsync.core.spi.ChangeFeed = assertNotNull(dav.changeFeed)

    private fun countRequests(method: String) = server.methodRequests.count { it.startsWith("$method ") }

    @Test
    fun anUnchangedTreeCostsOneConditionalRequestPerRegionAndReportsNothing() = runTest {
        server.syncCollection = false
        for (path in listOf("a.txt", "sub/b.txt", "sub/deep/c.txt", "other/d.txt")) {
            server.files["/dav/$path"] = path.encodeToByteArray()
        }
        val cursor = feed().latestCursor()

        val before = countRequests("PROPFIND")
        val page = feed().changes(cursor)

        assertEquals(emptyList(), page.changes, "an unchanged tree produced changes")
        assertTrue(page.complete, "a walk that reached every directory is a complete page")
        assertEquals(
            1,
            countRequests("PROPFIND") - before,
            "an unchanged root should stop the walk at its own 304, not descend into the tree",
        )
    }

    @Test
    fun aCreatedChangedDeletedAndRenamedFileEachArriveOnceFromTheConditionalWalk() = runTest {
        server.syncCollection = false
        server.files["/dav/stays.txt"] = "stays".encodeToByteArray()
        server.files["/dav/changes.txt"] = "one".encodeToByteArray()
        server.files["/dav/goes.txt"] = "goes".encodeToByteArray()
        server.files["/dav/old-name.txt"] = "renamed".encodeToByteArray()
        val cursor = feed().latestCursor()

        dav.write("created.txt", "new".encodeToByteArray())
        dav.write("changes.txt", "two, longer".encodeToByteArray())
        dav.delete("goes.txt", recursive = false)
        dav.move("old-name.txt", "new-name.txt")

        val changes = feed().changes(cursor).changes

        assertEquals(listOf("created.txt"), changes.pathsOf<Change.Created>())
        assertEquals(listOf("changes.txt"), changes.pathsOf<Change.Updated>())
        assertEquals(listOf("goes.txt"), changes.pathsOf<Change.Deleted>())
        val moved = changes.filterIsInstance<Change.Moved>()
        assertEquals(1, moved.size, "a rename has to arrive as one Move: $changes")
        assertEquals("new-name.txt", moved.single().path)
        assertEquals("old-name.txt", moved.single().from)
        assertEquals(4, changes.size, "nothing else changed: $changes")
    }

    @Test
    fun aServerThatIgnoresConditionalRequestsStillProducesTheSameDelta() = runTest {
        server.syncCollection = false
        server.conditionalRequests = false
        server.files["/dav/a.txt"] = "a".encodeToByteArray()
        server.files["/dav/sub/b.txt"] = "b".encodeToByteArray()
        val cursor = feed().latestCursor()
        val propfindsBefore = countRequests("PROPFIND")

        dav.write("a.txt", "aa".encodeToByteArray())
        dav.delete("sub/b.txt", recursive = false)
        dav.write("sub/c.txt", "c".encodeToByteArray())

        val page = feed().changes(cursor)

        assertTrue(page.complete)
        assertEquals(
            listOf("sub/c.txt"),
            page.changes.pathsOf<Change.Created>(),
            "the folder itself did not change, so only the new file is a creation",
        )
        assertEquals(listOf("a.txt"), page.changes.pathsOf<Change.Updated>())
        assertEquals(listOf("sub/b.txt"), page.changes.pathsOf<Change.Deleted>())
        assertEquals(
            3,
            countRequests("PROPFIND") - propfindsBefore,
            "the walk pays one request per directory when nothing answers 304, plus the probe the write path makes " +
                "before its DELETE — which is what a scan costs, and what a server without collection etags gives back",
        )
    }

    @Test
    fun theSyncCollectionTokenIsAcceptedBackAndCostsOneReport() = runTest {
        server.files["/dav/a.txt"] = "a".encodeToByteArray()
        server.files["/dav/sub/b.txt"] = "b".encodeToByteArray()
        val cursor = feed().latestCursor()

        val reportsBefore = countRequests("REPORT")
        val page = feed().changes(cursor)

        assertEquals(emptyList(), page.changes)
        assertTrue(page.complete)
        assertEquals(1, countRequests("REPORT") - reportsBefore, "a report is the whole delta in one request")
        assertEquals(server.currentSyncToken(), tokenOf(page.cursor), "the page carries the server's token for next time")
    }

    @Test
    fun theSyncCollectionTierReportsAWriteAnUpdateADeletionAndAMove() = runTest {
        server.files["/dav/changes.txt"] = "one".encodeToByteArray()
        server.files["/dav/goes.txt"] = "goes".encodeToByteArray()
        server.files["/dav/old-name.txt"] = "renamed".encodeToByteArray()
        val cursor = feed().latestCursor()

        dav.write("created.txt", "new".encodeToByteArray())
        dav.write("changes.txt", "two, longer".encodeToByteArray())
        dav.delete("goes.txt", recursive = false)
        dav.move("old-name.txt", "new-name.txt")

        val changes = feed().changes(cursor).changes

        assertEquals(listOf("created.txt"), changes.pathsOf<Change.Created>())
        assertEquals(listOf("changes.txt"), changes.pathsOf<Change.Updated>())
        assertEquals(listOf("goes.txt"), changes.pathsOf<Change.Deleted>())
        val moved = changes.filterIsInstance<Change.Moved>()
        assertEquals(1, moved.size, "a rename has to arrive as one Move: $changes")
        assertEquals("new-name.txt", moved.single().path)
        assertEquals("old-name.txt", moved.single().from)
    }

    @Test
    fun aTruncatedReportIsAPartialPageRatherThanAnEmptyOne() = runTest {
        server.files["/dav/a.txt"] = "a".encodeToByteArray()
        val cursor = feed().latestCursor()
        server.truncateReports = true

        dav.write("b.txt", "b".encodeToByteArray())
        val page = feed().changes(cursor)

        assertFalse(page.complete, "a report that says it is partial must not be read as the whole subtree")
    }

    @Test
    fun aRefusedTokenIsReportedAndTheNextCursorStartsOver() = runTest {
        server.files["/dav/a.txt"] = "a".encodeToByteArray()
        val cursor = feed().latestCursor()
        server.forgetSyncHistory()

        assertFailsWith<WebDavCursorInvalid> { feed().changes(cursor) }

        val fresh = feed().latestCursor()
        val page = feed().changes(fresh)
        assertEquals(emptyList(), page.changes)
        assertTrue(page.complete)
    }

    @Test
    fun anUnreadableCursorIsReportedAsSuch() = runTest {
        val failure = assertFailsWith<WebDavCursorInvalid> { feed().changes("not-a-cursor") }

        assertTrue(failure.message.orEmpty().isNotEmpty())
    }

    /**
     * The engine's half of the contract: a refused cursor is one scan, and the run still copies what is there.
     *
     * BackupEngine forgets a cursor the feed refuses and scans instead, so this measures the whole path rather than the
     * feed alone — including that the scan leaves a fresh cursor behind, which is what makes the *next* run incremental
     * again.
     */
    @Test
    fun aRefusedStoredCursorCostsOneScanAndLeavesAFreshCursorBehind() = runTest {
        val targetRoot = Files.createTempDirectory("wattsync-feed-target").toFile()
        try {
            server.files["/dav/keep.txt"] = "hello".encodeToByteArray()
            val local = NioLocalBackend(targetRoot)
            val cursors = InMemoryChangeCursorStore()
            val engine = BackupEngine(MessageDigestHasher(), InMemoryTransferLogStore(), cursors = cursors)
            val pair = backupPairFromWebDav()

            val first = engine.run(pair, dav, local)
            assertEquals(1, first.uploadedFiles)
            val stored = assertNotNull(cursors.cursor(pair.id, PairSide.SOURCE))

            server.forgetSyncHistory()
            server.files["/dav/second.txt"] = "more".encodeToByteArray()

            val second = engine.run(pair, dav, local)

            assertEquals(1, second.uploadedFiles, "the scan must find the file the refused cursor hid")
            assertContentEquals("more".encodeToByteArray(), File(targetRoot, "second.txt").readBytes())
            val refreshed = assertNotNull(cursors.cursor(pair.id, PairSide.SOURCE))
            assertTrue(refreshed != stored, "the refused cursor has to be replaced rather than kept")

            val reportsBefore = countRequests("REPORT")
            val third = engine.run(pair, dav, local)

            assertEquals(0, third.uploadedFiles)
            assertEquals(
                1,
                countRequests("REPORT") - reportsBefore,
                "the refreshed cursor is one the server accepts, so the run asks it instead of scanning again",
            )
        } finally {
            targetRoot.deleteRecursively()
        }
    }

    private fun backupPairFromWebDav(): SyncPair = SyncPair(
        id = "webdav-feed-pair",
        name = "webdav feed",
        source = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    private fun tokenOf(cursor: String): String? = WebDavFeedCursor.decode(cursor).syncToken
}

private inline fun <reified T : Change> List<Change>.pathsOf(): List<String> =
    filterIsInstance<T>().map { it.path }.sorted()
