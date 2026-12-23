package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonDriveBackend
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource
import wattsync.core.spi.Backend
import wattsync.core.spi.exists
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.state.InMemorySyncStateStore
import wattsync.core.state.PairSide
import wattsync.core.sync.TwoWaySyncEngine
import wattsync.core.test.FakeBackend

/**
 * A sync run that decides from Proton's event log instead of walking the account.
 *
 * This is what #116 is for: Proton's rules say a client syncs from Drive events and does not re-walk the tree, and a run
 * that lists is exactly the recursive traversal it forbids. Every test here starts with one run that has no cursor and
 * therefore scans — that is the bootstrap — and then measures what the runs after it cost and what they do: a create, a
 * new revision, a trash and a rename each arrive as themselves, with **no** folder enumeration on the Proton side, and
 * the two answers a client has to survive (a cursor too old to resume, a page that cannot cover the whole subtree) fall
 * back to a scan rather than to a wrong decision.
 *
 * The other client in these tests is a second connection to the same server: it makes the writes an incremental run is
 * supposed to notice, so the feed reports something the run did not itself record.
 */
class ProtonDriveIncrementalRunTest {

    private val address = "wattsync@example.com"

    private val identity = ProtonIdentity(semver = "0.1.0")

    private val cipher = JniProtonContentCipher()

    private val writtenAt = Instant.parse("2026-12-23T12:00:00Z")

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient
    private lateinit var ring: JniProtonKeyring
    private lateinit var gateway: DriveProtonDriveGateway
    private lateinit var other: DriveProtonDriveGateway
    private lateinit var target: FakeBackend
    private lateinit var cursors: InMemoryChangeCursorStore
    private lateinit var engine: TwoWaySyncEngine

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        scope = "drive",
    )

    private val tree = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/drive-tree.json",
        ).readText(),
    ).jsonObject

    /**
     * The pair a run is given.
     *
     * The source's [BackendType] is `LOCAL` because Proton has no type of its own until #103's gate opens, and the value is
     * a label no engine reads: what makes this side Proton is the gateway the backend was built over.
     */
    private fun pair() = SyncPair(
        id = "pair-1",
        name = "proton",
        source = EndpointRef(BackendType.LOCAL, "account", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        mode = SyncMode.TWO_WAY,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    /** The share the fixtures describe, with nothing in it: the runs here write everything they read. */
    private fun emptyShare(): MockProtonDriveServer.Fixtures {
        val recorded = MockProtonDriveServer.Fixtures.load()
        return MockProtonDriveServer.Fixtures(
            shares = recorded.shares,
            tree = recorded.tree.filter { it["LinkID"]?.jsonPrimitive?.content == ROOT_LINK },
            file = recorded.file,
            events = recorded.events,
        )
    }

    private fun gateway() = DriveProtonDriveGateway(
        transport = ProtonDriveTransport(
            http = http,
            identity = identity,
            sessions = object : ProtonSessionSource {
                override suspend fun current(): ProtonSession = session

                override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
            },
            baseUrl = server.baseUrl,
        ),
        keyring = ring,
        signer = ring.unlock(
            tree.getValue("address").jsonObject.getValue("lockedKey").jsonPrimitive.content.encodeToByteArray(),
            tree.getValue("address").jsonObject.getValue("passphrase").jsonPrimitive.content.encodeToByteArray(),
        ),
        shareId = "share-1",
        rootLinkId = ROOT_LINK,
        cipher = cipher,
        signatureAddress = address,
        now = { writtenAt },
    )

    @BeforeTest
    fun start() {
        server = MockProtonDriveServer(emptyShare())
        server.remembersWrites = true
        http = HttpClient(CIO)
        ring = JniProtonKeyring()
        gateway = gateway()
        other = gateway()
        target = FakeBackend()
        cursors = InMemoryChangeCursorStore()
        engine = TwoWaySyncEngine(
            MessageDigestHasher(),
            InMemoryTransferLogStore(),
            InMemorySyncStateStore(),
            cursors = cursors,
        )
        runBlocking {
            gateway.connect()
            other.connect()
        }
    }

    @AfterTest
    fun stop() {
        ring.close()
        http.close()
        server.close()
    }

    /** How many times the account's tree has been enumerated, which is the cost an incremental run must not pay. */
    private fun listings(): Int = server.requests.count { it.path.endsWith("/children") }

    /**
     * The bootstrap: a run with no cursor walks both sides and remembers where each one stands.
     *
     * Every test below starts here, because a feed answered before the tree has been read once would have no path to
     * place an event at.
     */
    private suspend fun bootstrap(): Backend {
        val proton = ProtonDriveBackend(gateway)
        engine.run(pair(), proton, target)
        return proton
    }

    private fun content(value: String) = value.encodeToByteArray()

    @Test
    fun aCreatedFileIsCopiedFromTheEventLogWithNoEnumeration() = runTest {
        val proton = bootstrap()
        other.upload("one.txt", content("one"))
        val before = listings()

        val summary = engine.run(pair(), proton, target)

        assertEquals(before, listings(), "an incremental run does not enumerate a folder, on either side")
        assertContentEquals(content("one"), target.read("one.txt"), "the created file arrived")
        assertEquals(1, summary.scannedFiles, "one path was mentioned, so one path was probed")
        assertTrue(target.exists("one.txt"))
    }

    @Test
    fun aNewRevisionIsCopiedWithoutEnumerating() = runTest {
        val proton = bootstrap()
        other.upload("two.txt", content("first"))
        engine.run(pair(), proton, target)
        other.upload("two.txt", content("second"))
        val before = listings()

        engine.run(pair(), proton, target)

        assertEquals(before, listings())
        assertContentEquals(content("second"), target.read("two.txt"), "the update replaced the copy")
    }

    @Test
    fun aTrashedFileIsRemovedFromTheOtherSide() = runTest {
        val proton = bootstrap()
        other.upload("three.txt", content("three"))
        engine.run(pair(), proton, target)
        assertTrue(target.exists("three.txt"))
        other.remove("three.txt")
        val before = listings()

        engine.run(pair(), proton, target)

        assertEquals(before, listings())
        assertFalse(target.exists("three.txt"), "the deletion arrived as a deletion, not as an absence to keep")
    }

    @Test
    fun aRenamedFileMovesTheCopyInsteadOfCopyingItAgain() = runTest {
        val proton = bootstrap()
        other.upload("four.txt", content("four"))
        engine.run(pair(), proton, target)
        other.move("four.txt", "four-renamed.txt")
        val before = listings()

        engine.run(pair(), proton, target)

        assertEquals(before, listings())
        assertTrue(target.exists("four-renamed.txt"), "the rename arrived at its new name")
        assertFalse(target.exists("four.txt"), "and not beside the old one")
        assertContentEquals(content("four"), target.read("four-renamed.txt"))
    }

    @Test
    fun aCursorTooOldToResumeScansOnceAndIsIncrementalAfterwards() = runTest {
        val proton = bootstrap()
        other.upload("five.txt", content("five"))
        val stale = cursors.cursor("pair-1", PairSide.SOURCE)
        assertTrue(stale != null, "the bootstrap remembered a cursor for the Proton side")
        server.staleCursors += stale
        val before = listings()

        engine.run(pair(), proton, target)

        assertTrue(listings() > before, "a refused cursor is a scan, never \"nothing changed\"")
        assertContentEquals(content("five"), target.read("five.txt"), "the scan found the file the cursor could not")

        other.upload("six.txt", content("six"))
        val afterScan = listings()
        engine.run(pair(), proton, target)

        assertEquals(afterScan, listings(), "the run after the reconciliation is incremental again")
        assertContentEquals(content("six"), target.read("six.txt"))
    }

    @Test
    fun aPageThatCannotCoverItsSubtreeIsRefusedRatherThanActedOn() = runTest {
        val proton = bootstrap()
        other.upload("seven.txt", content("seven"))
        engine.run(pair(), proton, target)
        assertTrue(target.exists("seven.txt"))

        server.unplaceableNextEvent = true
        other.upload("eight.txt", content("eight"))
        val before = listings()

        val summary = engine.run(pair(), proton, target)

        assertTrue(
            listings() > before,
            "a page with an event this run cannot place is a window, so the run reconciles instead of deciding from it",
        )
        assertContentEquals(
            content("eight"),
            target.read("eight.txt"),
            "and the file the page could not place is found by the scan rather than lost",
        )
        assertEquals(2, summary.scannedFiles, "the scan decides over the tree, not over the page")
    }

    private companion object {
        const val ROOT_LINK: String = "root-link"
    }
}
