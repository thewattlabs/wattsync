package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.proton.ProtonPathResolver
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource
import wattsync.core.spi.Change

/**
 * Proton's event log as a change feed: the recorded pages, translated into paths, with the two ways a page has to stop
 * saying anything about the whole tree.
 */
class ProtonDriveFeedTest {

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient
    private lateinit var ring: JniProtonKeyring

    private val identity = ProtonIdentity(semver = "0.1.0")

    private val tree = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/drive-tree.json",
        ).readText(),
    ).jsonObject

    private fun text(value: JsonObject, vararg path: String): String {
        var node: JsonObject = value
        for (step in path.dropLast(1)) {
            node = node.getValue(step).jsonObject
        }
        return node.getValue(path.last()).jsonPrimitive.content
    }

    @BeforeTest
    fun start() {
        server = MockProtonDriveServer()
        http = HttpClient(CIO)
        ring = JniProtonKeyring()
    }

    @AfterTest
    fun stop() {
        ring.close()
        http.close()
        server.close()
    }

    private fun transport() = ProtonDriveTransport(
        http = http,
        identity = identity,
        sessions = object : ProtonSessionSource {
            override suspend fun current(): ProtonSession = session

            override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
        },
        baseUrl = server.baseUrl,
    )

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        scope = "drive",
    )

    private fun addressKey(): ProtonKeyHandle = ring.unlock(
        text(tree, "address", "lockedKey").encodeToByteArray(),
        text(tree, "address", "passphrase").encodeToByteArray(),
    )

    private fun source(): ProtonDriveSource = ProtonDriveSource(
        transport(),
        ring,
        addressKey(),
        shareId = "share-1",
        rootLinkId = "root-link",
    )

    private suspend fun indexAlong(source: ProtonDriveSource): ProtonNodeIndex {
        val index = ProtonNodeIndex()
        val resolver = ProtonPathResolver(index, source)
        resolver.root(source.open())
        resolver.children("/")
        resolver.children("/photos")
        return index
    }

    @Test
    fun theEventLogBecomesChangesInThePathLanguage() = runTest {
        val source = source()
        val index = indexAlong(source)
        val feed = ProtonDriveFeed(transport(), source, index, volumeId = "volume-1")

        val page = feed.changes(cursor = "1")

        assertEquals("3", page.cursor, "the cursor is Proton's own, after the last page it answered")
        assertTrue(page.complete, "both pages mapped, so the page speaks for the whole subtree")
        assertEquals(2, page.changes.size, "the log's two events are two changes")

        val created = page.changes.filterIsInstance<Change.Created>().single()
        assertEquals("photos/wattsync-report.txt", created.path, "paths are the tree's own: relative, no leading slash")

        assertEquals(
            listOf<Change>(Change.Updated("photos/wattsync-report.txt")),
            page.changes.filter { it !is Change.Created },
            "the metadata event is read against the body the service answers now: the path it names is the one the index " +
                "already holds, so nothing moved and the node's metadata did",
        )
    }

    @Test
    fun aRenameInTheEventLogIsAMoveRatherThanDeleteThenCreate() = runTest {
        server.remembersWrites = true
        val transport = transport()
        val source = source()
        val index = indexAlong(source)
        val renamed = source.nameOf("photos-link", renamedName())

        val report = transport.link("volume-1", "report-link")
        transport.moveLink(
            "volume-1",
            "report-link",
            ProtonMoveLinkDto(
                parentLinkId = "photos-link",
                encryptedName = renamedName(),
                nodePassphrase = report.nodePassphrase,
                nameHash = renamedHash(),
                originalHash = report.nameHash,
                nameSignatureEmail = null,
            ),
        )

        val page = ProtonDriveFeed(transport, source, index, volumeId = "volume-1").changes(cursor = "0")

        assertEquals(
            listOf<Change>(Change.Moved(path = "photos/$renamed", from = "photos/wattsync-report.txt")),
            page.changes,
            "the event says the node's metadata changed; the body says where it is now, and a path the index does not " +
                "hold is a move rather than a delete and a create",
        )
    }

    @Test
    fun aPageThatCannotPlaceAnEventIsNeverComplete() = runTest {
        val source = source()
        source.open()
        val feed = ProtonDriveFeed(transport(), source, ProtonNodeIndex(), volumeId = "volume-1")

        val page = feed.changes(cursor = "1")

        assertTrue(
            page.changes.isEmpty(),
            "nothing is guessed: an event about a folder the run has not reached becomes no change",
        )
        assertEquals(false, page.complete, "and the page stops speaking for the subtree, so nothing is deleted from it")
    }

    @Test
    fun aStaleCursorIsRefusedRatherThanAnsweredEmpty() = runTest {
        val source = source()
        val feed = ProtonDriveFeed(transport(), source, indexAlong(source), volumeId = "volume-1")

        assertFailsWith<ProtonDriveError.CursorInvalid> { feed.changes(cursor = "0") }
    }

    @Test
    fun theFeedAsksTheAccountNothingUntilItIsAskedForAPage() = runTest {
        val source = source()
        val index = indexAlong(source)
        val before = server.requests.size

        val feed = ProtonDriveFeed(transport(), source, index, volumeId = "volume-1")

        assertEquals(
            before,
            server.requests.size,
            "the feed is pulled by a run: nothing here decides on its own to ask Proton anything",
        )

        feed.changes(cursor = "1")

        assertTrue(server.requests.size > before, "and it asks when a run does")
        assertEquals(
            listOf(
                "/drive/v2/volumes/volume-1/events/1",
                "/drive/v2/volumes/volume-1/links",
                "/drive/v2/volumes/volume-1/events/2",
                "/drive/v2/volumes/volume-1/links",
            ),
            server.requests.map { it.path }.takeLast(4),
            "a page at a time, each from the cursor the one before answered, and the bodies of each page in one request",
        )
    }

    @Test
    fun aRefusedCursorTellsTheConnectionItsTreeIsStale() = runTest {
        var stale = 0
        val source = source()
        val feed = ProtonDriveFeed(
            transport(),
            source,
            indexAlong(source),
            volumeId = "volume-1",
            onStaleTree = { stale += 1 },
        )

        assertFailsWith<ProtonDriveError.CursorInvalid> { feed.changes(cursor = "0") }

        assertEquals(
            1,
            stale,
            "a cursor too old to resume means the tree this run holds is not the tree there is, so the scan that " +
                "follows has to read the account rather than its own index",
        )
    }

    @Test
    fun theLatestCursorIsTheVolumesNewestEvent() = runTest {
        val source = source()

        assertEquals("3", ProtonDriveFeed(transport(), source, ProtonNodeIndex(), "volume-1").latestCursor())
    }

    @Test
    fun aPageBudgetThatRunsOutIsAWindow() = runTest {
        val source = source()
        val index = indexAlong(source)
        val feed = ProtonDriveFeed(transport(), source, index, volumeId = "volume-1", maxPages = 1)

        val page = feed.changes(cursor = "1")

        assertEquals("2", page.cursor, "one page in, the cursor is the first page's event id")
        assertEquals(false, page.complete, "a log that had more when the budget ran out is a window")
        assertEquals(1, page.changes.size)
    }

    /** The name the fixture's metadata event carries, still encrypted to its parent folder's key. */
    private fun renamedName(): String = metadataEvent().getValue("Name").jsonPrimitive.content

    /** The name hash that goes with it, which a move sends beside the name it re-sealed. */
    private fun renamedHash(): String = metadataEvent().getValue("Hash").jsonPrimitive.content

    private fun metadataEvent(): JsonObject = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/drive/events.json",
        ).readText(),
    ).jsonObject.getValue("responses").jsonObject
        .getValue("2").jsonObject
        .getValue("Events").jsonArray
        .first().jsonObject
        .getValue("Data").jsonObject
}
