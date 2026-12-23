package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonDriveBackend
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource
import wattsync.core.spi.BackendException
import wattsync.core.spi.Change
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.exists
import wattsync.core.spi.metadataOrNull

/**
 * The gateway over our own transport, driven through `ProtonDriveBackend` against the recorded server.
 *
 * This is the first time the whole stack is measured at once — backend, path resolver, index, source, transport, and the
 * native keyring — with nothing but the service faked. What the suite covers is the read half: the write half refuses
 * with an operation name until block encryption lands, and that refusal is itself tested.
 */
class DriveProtonDriveGatewayTest {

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

    private fun transport(baseUrl: String = server.baseUrl) = ProtonDriveTransport(
        http = http,
        identity = identity,
        sessions = object : ProtonSessionSource {
            override suspend fun current(): ProtonSession = session

            override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
        },
        baseUrl = baseUrl,
    )

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        scope = "drive",
    )

    private fun signer(): ProtonKeyHandle = ring.unlock(
        text(tree, "address", "lockedKey").encodeToByteArray(),
        text(tree, "address", "passphrase").encodeToByteArray(),
    )

    private fun gateway(baseUrl: String = server.baseUrl) = DriveProtonDriveGateway(
        transport = transport(baseUrl),
        keyring = ring,
        signer = signer(),
        shareId = "share-1",
        rootLinkId = "root-link",
        cipher = JniProtonContentCipher(),
    )

    private suspend fun connectedBackend(): Pair<DriveProtonDriveGateway, ProtonDriveBackend> {
        val gateway = gateway()
        gateway.connect()
        return gateway to ProtonDriveBackend(gateway)
    }

    @Test
    fun theTreeIsListedThroughTheBackendContract() = runTest {
        val (_, backend) = connectedBackend()

        val root = backend.list("")
        assertEquals(
            listOf("photos", "photos/wattsync-report.txt"),
            root.map { it.path },
            "the backend's list is recursive, and the resolver read each folder once",
        )
        assertTrue(root.first().isDirectory)
        assertTrue(backend.exists("photos"))

        val photos = backend.list("photos")
        assertEquals(listOf("photos/wattsync-report.txt"), photos.map { it.path })
        assertEquals(false, photos.single().isDirectory)
        assertEquals(11L, photos.single().sizeBytes)
    }

    @Test
    fun metadataAnswersTheNodeOrNothing() = runTest {
        val (_, backend) = connectedBackend()

        assertTrue(backend.metadataOrNull("photos")?.isDirectory == true)

        val file = backend.metadataOrNull("photos/wattsync-report.txt")
        assertEquals(false, file?.isDirectory)
        assertEquals(11L, file?.sizeBytes)

        assertFailsWith<NotFoundException> { backend.metadata("photos/nope.txt") }
    }

    @Test
    fun aPathResolvesThroughTheFoldersAboveIt() = runTest {
        val gateway = gateway()
        gateway.connect()

        val file = gateway.node("photos/wattsync-report.txt")

        assertEquals("report-link", file?.uid)
        assertEquals(false, file?.isDirectory)
        assertEquals(
            1,
            server.requests.count { it.path == "/drive/shares/share-1/folders/photos-link/children" },
            "a folder is read once per run, which is what the index is for",
        )
    }

    @Test
    fun aCallBeforeConnectIsRefusedRatherThanAnsweredEmpty() = runTest {
        val gateway = gateway()
        assertFalse(gateway.connected)

        assertFailsWith<BackendException> { gateway.children("") }
        assertFailsWith<BackendException> { gateway.node("") }
    }

    @Test
    fun theWriteHalfRefusesWithTheOperationItWasAskedFor() = runTest {
        val (gateway, backend) = connectedBackend()

        for (refusal in listOf<suspend () -> Unit>(
            { gateway.upload("photos/a.txt", byteArrayOf(1)) },
            { gateway.createFolder("photos/new") },
            { gateway.remove("photos/wattsync-report.txt") },
            { gateway.move("photos/wattsync-report.txt", "photos/b.txt") },
        )) {
            val failure = assertFailsWith<ProtonDriveError.Unsupported> { refusal() }
            assertTrue(
                failure.operation in setOf("upload", "createFolder", "remove", "move"),
                "the refusal must name what was asked for: ${failure.operation}",
            )
        }

        assertFailsWith<ProtonDriveError.Unsupported> {
            backend.write("photos/new.txt", byteArrayOf(1))
        }
    }

    @Test
    fun aDownloadDecryptsTheFileTheRevisionDescribes() = runTest {
        val (_, backend) = connectedBackend()

        val bytes = backend.read("photos/wattsync-report.txt")

        assertContentEquals("hello world".encodeToByteArray(), bytes)
        assertEquals(
            listOf(
                "/drive/shares/share-1/files/report-link/revisions/revision-1",
                "/drive/blocks/block-0",
            ),
            server.requests.map { it.path }.filter { it.startsWith("/drive/shares/share-1/files") || it.startsWith("/drive/blocks") },
            "the revision first, then its one block, and the file read once",
        )
    }

    /**
     * The recorded server again, with the file's `Revision` body edited as [edit] says.
     *
     * The key material and the block content stay as they were recorded; only the revision's own claims change, which is
     * what a service answering differently about the same file looks like.
     */
    private fun serverServingRevision(edit: MutableMap<String, JsonElement>.() -> Unit): MockProtonDriveServer {
        val fixtures = MockProtonDriveServer.Fixtures.load()
        val revision = fixtures.file.getValue("Revision").jsonObject
        val file = JsonObject(
            fixtures.file.toMutableMap().also { fields ->
                fields["Revision"] = JsonObject(revision.toMutableMap().also(edit))
            },
        )
        return MockProtonDriveServer(
            MockProtonDriveServer.Fixtures(
                shares = fixtures.shares,
                tree = fixtures.tree,
                file = file,
                events = fixtures.events,
            ),
        )
    }

    @Test
    fun aDownloadClosesTheFileKeyItUnlocked() = runTest {
        val (gateway, _) = connectedBackend()
        gateway.node("photos/wattsync-report.txt")
        val before = ring.handleCount

        gateway.download("photos/wattsync-report.txt")

        assertEquals(
            before,
            ring.handleCount,
            "a file key is unlocked for one download and closed again, so nothing accumulates per file",
        )
    }

    @Test
    fun aDownloadOfAFolderOrAnAbsentPathIsRefused() = runTest {
        val (gateway, _) = connectedBackend()

        assertFailsWith<ProtonDriveError.Malformed> { gateway.download("photos") }
        assertFailsWith<ProtonDriveError.NotFound> { gateway.download("photos/nope.txt") }
    }

    @Test
    fun aDownloadWhoseBlockDoesNotHashToItsDigestIsRefusedBeforeItIsDecrypted() = runTest {
        val (_, backend) = connectedBackend()
        backend.list("")
        server.corruptBlock = true

        val failure = assertFailsWith<ProtonDriveError.CorruptBlock> {
            backend.read("photos/wattsync-report.txt")
        }

        assertEquals(0, failure.index)
        assertTrue(
            "digest" in failure.message.orEmpty(),
            "the refusal says what was checked: ${failure.message}",
        )
    }

    @Test
    fun aDownloadWhoseDigestsTheManifestDoesNotCoverIsRefusedBeforeABlockIsFetched() = runTest {
        val edited = serverServingRevision {
            val blocks = getValue("Blocks").jsonArray
            put(
                "Blocks",
                JsonArray(
                    blocks.map { block ->
                        JsonObject(
                            block.jsonObject.toMutableMap().also {
                                it["Hash"] = JsonPrimitive("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
                            },
                        )
                    },
                ),
            )
        }
        try {
            val failure = assertFailsWith<ProtonDriveError.ManifestUnverified> {
                ProtonDriveBackend(gateway(edited.baseUrl).also { it.connect() })
                    .read("photos/wattsync-report.txt")
            }

            assertEquals("revision-1", failure.revisionId)
            assertTrue(
                edited.requests.none { it.path.startsWith("/drive/blocks") },
                "a manifest that does not cover the file's digests is refused before a byte is fetched: " +
                    edited.requests.map { it.path },
            )
        } finally {
            edited.close()
        }
    }

    @Test
    fun aRevisionWithNoManifestSignatureIsRefusedRatherThanTrustedToTheService() = runTest {
        val edited = serverServingRevision { remove("ManifestSignature") }
        try {
            val failure = assertFailsWith<ProtonDriveError.ManifestUnverified> {
                ProtonDriveBackend(gateway(edited.baseUrl).also { it.connect() })
                    .read("photos/wattsync-report.txt")
            }

            assertTrue(
                "no manifest signature" in failure.message.orEmpty(),
                "the refusal says what was missing: ${failure.message}",
            )
            assertTrue(edited.requests.none { it.path.startsWith("/drive/blocks") })
        } finally {
            edited.close()
        }
    }

    @Test
    fun aRevisionWithAThumbnailIsRefusedRatherThanVerifiedOverTheBlocksAlone() = runTest {
        val edited = serverServingRevision {
            put("Thumbnail", JsonPrimitive(1))
            put("ThumbnailHash", JsonPrimitive("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        }
        try {
            val failure = assertFailsWith<ProtonDriveError.ManifestUnverified> {
                ProtonDriveBackend(gateway(edited.baseUrl).also { it.connect() })
                    .read("photos/wattsync-report.txt")
            }

            assertTrue(
                "thumbnail" in failure.message.orEmpty(),
                "the refusal names the field it cannot place: ${failure.message}",
            )
            assertTrue(edited.requests.none { it.path.startsWith("/drive/blocks") })
        } finally {
            edited.close()
        }
    }

    @Test
    fun theEventLogArrivesWithTheConnectionAndLeavesWithIt() = runTest {
        val gateway = gateway()
        val backend = ProtonDriveBackend(gateway)
        assertNull(gateway.changeFeed, "a cursor means nothing before the tree has been read once")
        assertNull(backend.changeFeed)

        gateway.connect()

        val feed = gateway.changeFeed
        assertTrue(feed is ProtonDriveFeed, "the volume's log, over the index the resolver built: $feed")
        assertSame(feed, backend.changeFeed, "the backend hands on the gateway's feed rather than its own copy")

        gateway.close()
        assertNull(gateway.changeFeed, "a closed connection has no cursor to keep")
        assertNull(backend.changeFeed)
    }

    @Test
    fun theLogIsAnsweredInThePathLanguageThePairSpeaks() = runTest {
        val (gateway, backend) = connectedBackend()
        backend.list("")

        val feed = gateway.changeFeed!!
        val page = feed.changes(cursor = "1")

        assertEquals("3", page.cursor, "the cursor is Proton's own, after the last page it answered")
        assertTrue(page.complete, "every event was placed, so the page speaks for the whole subtree")
        assertEquals(
            listOf("photos/wattsync-report.txt"),
            page.changes.filterIsInstance<Change.Created>().map { it.path },
            "an event's path is the tree's own: relative to the pair root, no leading slash",
        )
        assertEquals(
            "photos/wattsync-report.txt",
            page.changes.filterIsInstance<Change.Moved>().single().from,
            "a rename starts where the index remembers the link",
        )
        assertEquals("3", feed.latestCursor(), "the newest cursor is where a first run starts")
    }

    @Test
    fun aCursorProtonNoLongerHonoursIsRefusedRatherThanAnsweredEmpty() = runTest {
        val (gateway, backend) = connectedBackend()
        backend.list("")

        assertFailsWith<ProtonDriveError.CursorInvalid> { gateway.changeFeed!!.changes(cursor = "0") }
    }

    @Test
    fun aShareThatNamesNoVolumeIsRefusedRatherThanGivenAFeedItCannotAddress() = runTest {
        val fixtures = MockProtonDriveServer.Fixtures.load()
        val share = fixtures.shares.getValue("Share").jsonObject
        val volumeLess = MockProtonDriveServer(
            MockProtonDriveServer.Fixtures(
                shares = JsonObject(
                    fixtures.shares.toMutableMap().also {
                        it["Share"] = JsonObject(share.toMutableMap().also { fields -> fields.remove("VolumeID") })
                    },
                ),
                tree = fixtures.tree,
                file = fixtures.file,
                events = fixtures.events,
            ),
        )
        try {
            val broken = DriveProtonDriveGateway(
                transport = transport(volumeLess.baseUrl),
                keyring = ring,
                signer = signer(),
                shareId = "share-1",
                rootLinkId = "root-link",
                cipher = JniProtonContentCipher(),
            )

            val failure = assertFailsWith<ProtonDriveError.Malformed> { broken.connect() }

            assertTrue("volume id" in failure.message.orEmpty(), "the refusal must say what is missing: ${failure.message}")
            assertFalse(broken.connected, "a share that cannot carry a cursor must not look connected")
            assertNull(broken.changeFeed)
        } finally {
            volumeLess.close()
        }
    }

    @Test
    fun aConnectThatCannotUnlockLeavesTheGatewayDisconnected() = runTest {
        val signer = signer()
        ring.close(signer)
        val broken = DriveProtonDriveGateway(
            transport = transport(),
            keyring = ring,
            signer = signer,
            shareId = "share-1",
            rootLinkId = "root-link",
            cipher = JniProtonContentCipher(),
        )

        assertFailsWith<ProtonKeyException> { broken.connect() }
        assertFalse(broken.connected, "a failed connect must leave nothing half-open")
    }
}
