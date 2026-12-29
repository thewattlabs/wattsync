package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlin.time.Instant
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
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonDriveBackend
import wattsync.core.proton.ProtonExtendedAttributes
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
 * native keyring — with nothing but the service faked. The write half is measured the same way and against the same
 * server: what a create, a revision and a folder actually send, and whether what they sent can be read back with the
 * keys a download would use. What still refuses — removal and moving — says so with an operation name, and that refusal
 * is tested too.
 */
class DriveProtonDriveGatewayTest {

    /** The address the fixture's keys belong to, so a write names the key that signed it. */
    private val address = "wattsync@example.com"

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient
    private lateinit var ring: JniProtonKeyring

    private val identity = ProtonIdentity(semver = "0.1.0")

    private val cipher = JniProtonContentCipher()

    /** The instant every write in this suite claims, so the attributes it carries are comparable. */
    private val writtenAt = Instant.parse("2026-12-23T12:00:00Z")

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
        cipher = cipher,
        signatureAddress = address,
        now = { writtenAt },
    )

    /**
     * One node key from the recorded tree, unlocked with the passphrase the fixture carries.
     *
     * A write's own values are encrypted to the folder that holds them, so a test that wants to read them back needs that
     * folder's key — the same handle the gateway holds, unlocked the same way.
     */
    private fun fixtureKey(linkId: String): ProtonKeyHandle {
        val node = tree.getValue("nodes").jsonArray.map { it.jsonObject }
            .first { it.getValue("linkID").jsonPrimitive.content == linkId }
        return ring.unlock(
            node.getValue("nodeKey").jsonPrimitive.content.encodeToByteArray(),
            node.getValue("passphrase").jsonPrimitive.content.encodeToByteArray(),
        )
    }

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
            server.requests.count { it.path == "/drive/v2/volumes/volume-1/folders/photos-link/children" },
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
    fun aRemovalMovesTheNodeToTheTrash() = runTest {
        val (gateway, backend) = connectedBackend()

        backend.delete("photos/wattsync-report.txt", recursive = false)

        val trash = server.requestsTo("/drive/v2/volumes/volume-1/trash_multiple").single()
        assertEquals("POST", trash.method)
        assertEquals(
            listOf("report-link"),
            trash.jsonBody().getValue("LinkIDs").jsonArray.map { it.jsonPrimitive.content },
            "removal is the trash endpoint, and it names the link the path resolved to",
        )
        assertNull(gateway.node("photos/wattsync-report.txt"), "a node the service trashed is no longer at its path")
        assertTrue(backend.exists("photos"), "removing a file leaves the folder it was in")
    }

    @Test
    fun aTrashTheServiceRefusesRecordsNothing() = runTest {
        val (gateway, backend) = connectedBackend()
        server.trashResponseCode = 2501

        val failure = assertFailsWith<ProtonDriveError.LinkRefused> {
            backend.delete("photos/wattsync-report.txt", recursive = false)
        }

        assertEquals("report-link", failure.linkId)
        assertEquals(2501, failure.code)
        assertEquals(
            "report-link",
            gateway.node("photos/wattsync-report.txt")?.uid,
            "a per-link refusal in a 200 is a refusal: the node is still where the tree says it is",
        )
    }

    @Test
    fun aMoveReEncryptsTheNameAndThePassphraseForItsNewFolder() = runTest {
        val (gateway, backend) = connectedBackend()

        backend.move("photos/wattsync-report.txt", "moved.txt")

        val move = server.requestsTo("/drive/v2/volumes/volume-1/links/report-link/move").single()
        assertEquals("PUT", move.method)
        val body = move.jsonBody()
        assertEquals("root-link", body.getValue("ParentLinkID").jsonPrimitive.content)
        assertEquals(address, body.getValue("NameSignatureEmail").jsonPrimitive.content)
        val link = server.fixtures.linkAt("report-link")!!
        assertEquals(
            link.getValue("Hash").jsonPrimitive.content,
            body.getValue("OriginalHash").jsonPrimitive.content,
            "the hash the node has now is what the service compares against, so a rename in between is a refusal",
        )

        val root = fixtureKey("root-link")
        try {
            assertEquals(
                ring.lookupHash(
                    root,
                    server.fixtures.linkAt("root-link")!!.getValue("FolderProperties").jsonObject
                        .getValue("NodeHashKey").jsonPrimitive.content.encodeToByteArray(),
                    "moved.txt",
                ),
                body.getValue("Hash").jsonPrimitive.content,
                "the name is indexed by the hash key of the folder the node moved into, not the one it left",
            )
            assertEquals(
                "moved.txt",
                ring.decryptName(
                    parent = root,
                    encryptedName = body.getValue("Name").jsonPrimitive.content.encodeToByteArray(),
                    signer = signer(),
                ),
                "the new folder's key is what the name is encrypted to",
            )

            val nodeKey = ring.unlockChild(
                parent = root,
                lockedKey = link.getValue("NodeKey").jsonPrimitive.content.encodeToByteArray(),
                encryptedPassphrase = body.getValue("NodePassphrase").jsonPrimitive.content.encodeToByteArray(),
                passphraseSignature = link.getValue("NodePassphraseSignature").jsonPrimitive.content
                    .encodeToByteArray(),
                signer = signer(),
            )
            try {
                val original = fixtureKey("report-link")
                try {
                    assertEquals(
                        ring.fingerprint(original),
                        ring.fingerprint(nodeKey),
                        "the same key, reachable through the folder it moved into: that is what re-encrypting the " +
                            "passphrase means",
                    )
                } finally {
                    ring.close(original)
                }
            } finally {
                ring.close(nodeKey)
            }
        } finally {
            ring.close(root)
        }

        val photos = fixtureKey("photos-link")
        try {
            assertFailsWith<ProtonKeyException> {
                ring.decryptName(
                    parent = photos,
                    encryptedName = body.getValue("Name").jsonPrimitive.content.encodeToByteArray(),
                    signer = signer(),
                )
            }
        } finally {
            ring.close(photos)
        }

        assertEquals("report-link", gateway.node("moved.txt")?.uid, "the node is found where it went")
        assertNull(gateway.node("photos/wattsync-report.txt"), "and not where it came from")
    }

    @Test
    fun aMoveOntoAnOccupiedNameTrashesTheOccupantFirst() = runTest {
        val (gateway, backend) = connectedBackend()
        backend.createDirectory("photos/taken")

        backend.move("photos/wattsync-report.txt", "photos/taken")

        val trashed = server.requestsTo("/drive/v2/volumes/volume-1/trash_multiple").single()
        assertEquals(
            listOf(MockProtonDriveServer.CREATED_FOLDER_ID),
            trashed.jsonBody().getValue("LinkIDs").jsonArray.map { it.jsonPrimitive.content },
            "Proton's move renames into a folder rather than replacing what is named there, so the name is freed first",
        )
        assertTrue(
            server.requests.indexOf(trashed) <
                server.requests.indexOf(server.requestsTo("/drive/v2/volumes/volume-1/links/report-link/move").single()),
            "the trash comes before the move, which is the order the rule names",
        )
        assertEquals("report-link", gateway.node("photos/taken")?.uid, "the file is now where the folder was")
        assertNull(gateway.node("photos/wattsync-report.txt"))
    }

    @Test
    fun aMoveTheServiceRefusesRecordsNothing() = runTest {
        val (gateway, backend) = connectedBackend()
        server.failNextStatus = 404

        assertFailsWith<ProtonDriveError.NotFound> {
            backend.move("photos/wattsync-report.txt", "moved.txt")
        }

        assertEquals("report-link", gateway.node("photos/wattsync-report.txt")?.uid)
        assertNull(gateway.node("moved.txt"), "nothing is recorded before the service has answered")
    }

    @Test
    fun aMoveOrRemovalOfTheRootOrOfAnAbsentPathIsRefused() = runTest {
        val (gateway, _) = connectedBackend()

        assertFailsWith<ProtonDriveError.Malformed> { gateway.remove("") }
        assertFailsWith<ProtonDriveError.Malformed> { gateway.move("", "moved.txt") }
        assertFailsWith<ProtonDriveError.Malformed> { gateway.move("photos", "") }
        assertFailsWith<ProtonDriveError.NotFound> { gateway.remove("absent.txt") }
        assertFailsWith<ProtonDriveError.NotFound> { gateway.move("absent.txt", "photos/absent.txt") }
        assertFailsWith<ProtonDriveError.NotFound> { gateway.move("photos/wattsync-report.txt", "absent/moved.txt") }
        assertTrue(
            server.requestsTo("/drive/v2/volumes/volume-1/trash_multiple").isEmpty(),
            "a refused move or removal sends nothing at all",
        )
        assertTrue(
            server.requests.filter { it.path.endsWith("/move") }.isEmpty(),
            "and neither does it move something it refused",
        )
    }

    @Test
    fun aFolderCannotBeMovedIntoItself() = runTest {
        val (gateway, _) = connectedBackend()
        gateway.createFolder("photos/album")

        assertFailsWith<ProtonDriveError.Malformed> { gateway.move("photos/album", "photos/album/inside") }

        assertTrue(
            server.requestsTo("/drive/v2/volumes/volume-1/links/created-folder-1/move").isEmpty(),
            "a folder moved under itself would be a tree with no root, so the request is never made",
        )
    }

    @Test
    fun aWriteCreatesAFileWhoseRevisionDownloadsBack() = runTest {
        val (gateway, backend) = connectedBackend()
        val content = "hello world".encodeToByteArray()

        backend.write("photos/new.txt", content)

        assertEquals(
            listOf(
                "/drive/v2/volumes/volume-1/files",
                "/drive/blocks",
                "/upload/blocks/created-revision-1/1",
                "/drive/v2/volumes/volume-1/files/created-file-1/revisions/created-revision-1",
            ),
            server.requests.map { it.path }.takeLast(4),
            "a create names the link, asks where its blocks go, sends them, and only then commits",
        )
        assertEquals(MockProtonDriveServer.CREATED_FILE_ID, gateway.node("photos/new.txt")?.uid)
        assertEquals(11L, gateway.node("photos/new.txt")?.sizeBytes)

        val create = server.requestsTo("/drive/v2/volumes/volume-1/files").single().jsonBody()
        assertEquals("photos-link", create.getValue("ParentLinkID").jsonPrimitive.content)
        assertEquals(address, create.getValue("SignatureAddress").jsonPrimitive.content)
        assertTrue(
            create.getValue("Hash").jsonPrimitive.content.matches(Regex("[0-9a-f]{64}")),
            "the name is indexed by the hex digest the folder's hash key produces: ${create.getValue("Hash")}",
        )

        val blockRequest = server.requestsTo("/drive/blocks").single().jsonBody()
        assertEquals("volume-1", blockRequest.getValue("VolumeID").jsonPrimitive.content)
        assertEquals("address-1", blockRequest.getValue("AddressID").jsonPrimitive.content)
        assertEquals(MockProtonDriveServer.CREATED_FILE_ID, blockRequest.getValue("LinkID").jsonPrimitive.content)
        assertEquals(MockProtonDriveServer.CREATED_REVISION_ID, blockRequest.getValue("RevisionID").jsonPrimitive.content)
        val declared = blockRequest.getValue("BlockList").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf(1),
            declared.map { it.getValue("Index").jsonPrimitive.int },
            "an upload numbers its blocks from 1, as both clients Proton ships do",
        )

        val uploaded = server.uploadedBlocks.single()
        assertEquals("upload-token-1", uploaded.token)
        val payload = uploaded.blockPayload()
        assertTrue(
            ring.verifyBlock(ring.blockDigest(payload), payload),
            "the bytes that were sent hash to their own digest, which is the value a download checks",
        )

        val commit = server.requestsTo(
            "/drive/v2/volumes/volume-1/files/created-file-1/revisions/created-revision-1",
        ).single()
        assertEquals("PUT", commit.method)
        val body = commit.jsonBody()
        assertEquals(address, body.getValue("SignatureAddress").jsonPrimitive.content)
        ring.verifyManifest(
            signer = signer(),
            digests = server.uploadedBlocks.sortedBy { it.index }
                .map { ring.blockDigest(it.blockPayload()) },
            signature = body.getValue("ManifestSignature").jsonPrimitive.content.encodeToByteArray(),
        )

        val photos = fixtureKey("photos-link")
        try {
            assertEquals(
                "new.txt",
                ring.decryptName(
                    parent = photos,
                    encryptedName = create.getValue("Name").jsonPrimitive.content.encodeToByteArray(),
                    signer = signer(),
                ),
                "the service is told a name the folder's own key opens",
            )

            val nodeKey = ring.unlockChild(
                parent = photos,
                lockedKey = create.getValue("NodeKey").jsonPrimitive.content.encodeToByteArray(),
                encryptedPassphrase = create.getValue("NodePassphrase").jsonPrimitive.content.encodeToByteArray(),
                passphraseSignature = create.getValue("NodePassphraseSignature").jsonPrimitive.content.encodeToByteArray(),
                signer = signer(),
            )
            try {
                val attributes = ring.decryptXattr(
                    node = nodeKey,
                    encryptedXattr = body.getValue("XAttr").jsonPrimitive.content.encodeToByteArray(),
                    signer = signer(),
                )
                assertEquals(11L, attributes.sizeBytes)
                assertEquals(listOf(11L), attributes.blockSizes)
                assertEquals(
                    "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed",
                    attributes.digests.getValue("SHA1"),
                    "the attributes carry the plaintext digest of what was written",
                )
                assertEquals(writtenAt.toString(), attributes.modificationTime)

                val contentKey = ring.unwrapContentKey(
                    nodeKey,
                    create.getValue("ContentKeyPacket").jsonPrimitive.content,
                )
                assertContentEquals(
                    content,
                    cipher.decryptBlock(contentKey, payload),
                    "the block was encrypted with the key the create advertised, so a download opens it",
                )
            } finally {
                ring.close(nodeKey)
            }
        } finally {
            ring.close(photos)
        }
    }

    /**
     * The attributes the last commit sealed, opened the way a download opens them.
     *
     * A revision's `XAttr` is encrypted to the file's own key and signed by the address key, so reading it back needs
     * both: the created node's key out of the folder that holds it, and the signer. That is the whole check — a value
     * this test can read is a value a later download can read.
     */
    private fun attributesOfTheCommit(create: JsonObject, commit: JsonObject): ProtonExtendedAttributes {
        val parent = fixtureKey("photos-link")
        try {
            val nodeKey = ring.unlockChild(
                parent = parent,
                lockedKey = create.getValue("NodeKey").jsonPrimitive.content.encodeToByteArray(),
                encryptedPassphrase = create.getValue("NodePassphrase").jsonPrimitive.content.encodeToByteArray(),
                passphraseSignature = create.getValue("NodePassphraseSignature").jsonPrimitive.content.encodeToByteArray(),
                signer = signer(),
            )
            try {
                return ring.decryptXattr(
                    node = nodeKey,
                    encryptedXattr = commit.getValue("XAttr").jsonPrimitive.content.encodeToByteArray(),
                    signer = signer(),
                )
            } finally {
                ring.close(nodeKey)
            }
        } finally {
            ring.close(parent)
        }
    }

    @Test
    fun aWriteCutsThePlaintextIntoBlocksOfFourMebibytes() = runTest {
        val (_, backend) = connectedBackend()
        val content = ByteArray(ProtonDriveUpload.BLOCK_SIZE + 1000) { index -> (index % 251).toByte() }

        backend.write("photos/big.bin", content)

        val declared = server.requestsTo("/drive/blocks").single().jsonBody()
            .getValue("BlockList").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf(1, 2),
            declared.map { it.getValue("Index").jsonPrimitive.int },
            "4 MiB and a little is two blocks, numbered from 1 as Proton's own clients number them",
        )
        for ((position, uploaded) in server.uploadedBlocks.sortedBy { it.index }.withIndex()) {
            assertTrue(
                ring.verifyBlock(ring.blockDigest(uploaded.blockPayload()), uploaded.blockPayload()),
                "block ${uploaded.index} arrived as the digest its own ciphertext gives",
            )
        }

        val attributes = attributesOfTheCommit(
            server.requestsTo("/drive/v2/volumes/volume-1/files").single().jsonBody(),
            server.requestsTo("/drive/v2/volumes/volume-1/files/created-file-1/revisions/created-revision-1")
                .single().jsonBody(),
        )
        assertEquals(
            listOf(ProtonDriveUpload.BLOCK_SIZE.toLong(), 1000L),
            attributes.blockSizes,
            "the layout the attributes declare is the cut the blocks were made with",
        )
        assertEquals((ProtonDriveUpload.BLOCK_SIZE + 1000).toLong(), attributes.sizeBytes)
    }

    @Test
    fun aWriteOfNothingIsAFileWithNoBlocks() = runTest {
        val (_, backend) = connectedBackend()

        backend.write("photos/empty.txt", ByteArray(0))

        assertTrue(
            server.requestsTo("/drive/blocks").isEmpty(),
            "an empty file asks for no block place, as the SDK's own chunk count does",
        )
        assertTrue(server.uploadedBlocks.isEmpty())
        val create = server.requestsTo("/drive/v2/volumes/volume-1/files").single().jsonBody()
        val commit = server.requestsTo(
            "/drive/v2/volumes/volume-1/files/created-file-1/revisions/created-revision-1",
        ).single().jsonBody()
        val attributes = attributesOfTheCommit(create, commit)
        assertEquals(0L, attributes.sizeBytes)
        assertTrue(attributes.blockSizes.isEmpty(), "no blocks, no sizes: ${attributes.blockSizes}")
        assertEquals(
            "da39a3ee5e6b4b0d3255bfef95601890afd80709",
            attributes.digests.getValue("SHA1"),
            "the digest of nothing, which is what a download of an empty file compares against",
        )
        ring.verifyManifest(
            signer = signer(),
            digests = emptyList(),
            signature = commit.getValue("ManifestSignature").jsonPrimitive.content.encodeToByteArray(),
        )
    }

    @Test
    fun aWriteOverAnExistingFileIsANewRevisionOfTheSameLink() = runTest {
        val (gateway, backend) = connectedBackend()
        val content = "hello world".encodeToByteArray()

        backend.write("photos/wattsync-report.txt", content)

        assertTrue(
            server.requestsTo("/drive/v2/volumes/volume-1/files").isEmpty(),
            "an existing file is revised rather than created a second time at one name",
        )
        val draft = server.requestsTo("/drive/v2/volumes/volume-1/files/report-link/revisions").single()
        assertEquals("POST", draft.method)
        assertEquals(
            "revision-1",
            draft.jsonBody().getValue("CurrentRevisionID").jsonPrimitive.content,
            "the new revision names the one it supersedes, which is what makes the update atomic",
        )
        assertEquals(
            1,
            server.requestsTo("/drive/v2/volumes/volume-1/files/report-link/revisions/draft-revision-1").size,
            "the commit goes to the draft the service answered",
        )
        assertEquals("report-link", gateway.node("photos/wattsync-report.txt")?.uid)

        val nodeKey = fixtureKey("report-link")
        try {
            val contentKey = ring.unwrapContentKey(
                nodeKey,
                server.fixtures.linkAt("report-link")!!.getValue("FileProperties").jsonObject
                    .getValue("ContentKeyPacket").jsonPrimitive.content,
            )
            assertContentEquals(
                content,
                cipher.decryptBlock(contentKey, server.uploadedBlocks.single().blockPayload()),
                "a new revision is encrypted with the content key the file already had, or its earlier versions " +
                    "would stop opening",
            )
        } finally {
            ring.close(nodeKey)
        }
    }

    @Test
    fun aWriteTheServiceRefusesRecordsNothing() = runTest {
        val (gateway, backend) = connectedBackend()
        server.failNextStatus = 404

        assertFailsWith<ProtonDriveError.NotFound> {
            backend.write("photos/new.txt", byteArrayOf(1))
        }

        assertNull(gateway.node("photos/new.txt"), "nothing is recorded before the service has answered")
        assertFalse(backend.exists("photos/new.txt"))
    }

    @Test
    fun aFolderIsCreatedUnderTheFolderThatHoldsItAndCanBeWrittenInto() = runTest {
        val (_, backend) = connectedBackend()

        backend.createDirectory("photos/album/2024")

        val creates = server.requestsTo("/drive/v2/volumes/volume-1/folders")
        assertEquals(2, creates.size, "each missing level is one create")
        assertEquals("photos-link", creates[0].jsonBody().getValue("ParentLinkID").jsonPrimitive.content)
        assertEquals(
            MockProtonDriveServer.CREATED_FOLDER_ID,
            creates[1].jsonBody().getValue("ParentLinkID").jsonPrimitive.content,
            "the second level is created in the first, whose id the service answered rather than one the client guessed",
        )
        assertTrue(
            creates.all { create ->
                create.jsonBody().getValue("NodeHashKey").jsonPrimitive.content
                    .startsWith("-----BEGIN PGP MESSAGE-----")
            },
            "a folder is created with the hash key its own children are indexed under",
        )
        assertTrue(backend.metadata("photos/album/2024").isDirectory)

        backend.write("photos/album/inside.txt", "hello world".encodeToByteArray())

        assertEquals(
            MockProtonDriveServer.CREATED_FOLDER_ID,
            server.requestsTo("/drive/v2/volumes/volume-1/files").single().jsonBody()
                .getValue("ParentLinkID").jsonPrimitive.content,
            "a file is written into a folder this run created, which needs that folder's key rather than a listing",
        )
    }

    @Test
    fun aFolderThatIsAlreadyThereIsAnsweredRatherThanCreatedAgain() = runTest {
        val (gateway, _) = connectedBackend()

        gateway.createFolder("photos")
        gateway.createFolder("photos/album")
        gateway.createFolder("photos/album")

        assertEquals(
            1,
            server.requestsTo("/drive/v2/volumes/volume-1/folders").size,
            "a path that already holds a folder is the tree the caller asked for",
        )
        assertTrue(gateway.node("photos/album")?.isDirectory == true)
    }

    @Test
    fun aWriteIntoAFolderThatIsNotThereIsRefusedRatherThanGuessedAt() = runTest {
        val (gateway, _) = connectedBackend()

        assertFailsWith<ProtonDriveError.NotFound> { gateway.upload("nowhere/a.txt", byteArrayOf(1)) }
        assertFailsWith<ProtonDriveError.NotFound> { gateway.createFolder("nowhere/album") }
        assertFailsWith<ProtonDriveError.Malformed> { gateway.upload("photos", byteArrayOf(1)) }
        assertFailsWith<ProtonDriveError.Malformed> { gateway.createFolder("photos/wattsync-report.txt") }
        assertFailsWith<ProtonDriveError.Malformed> {
            gateway.upload("photos/wattsync-report.txt/deeper.txt", byteArrayOf(1))
        }
    }

    @Test
    fun aStreamedWriteIsReadableBack() = runTest {
        server.remembersWrites = true
        val (gateway, backend) = connectedBackend()
        val content = "a streamed write, in three-byte pieces".encodeToByteArray()

        val sink = gateway.openSink("photos/streamed.txt")
        try {
            var offset = 0
            while (offset < content.size) {
                val length = minOf(3, content.size - offset)
                sink.write(content, offset, length)
                offset += length
            }
        } finally {
            sink.close()
        }

        assertContentEquals(
            content,
            backend.read("photos/streamed.txt"),
            "a sink that fills a block from three-byte writes commits the same file the whole-file write would",
        )
    }

    @Test
    fun anAbandonedStreamLeavesNoFileBehind() = runTest {
        val (gateway, _) = connectedBackend()

        val sink = gateway.openSink("photos/abandoned.txt")
        sink.write("half a file".encodeToByteArray(), 0, 6)
        sink.abort()

        assertNull(
            gateway.node("photos/abandoned.txt"),
            "an abandoned create commits nothing, so the tree never learns the name",
        )
    }

    /**
     * The two fields a v2 place request carries beside a block's index.
     *
     * Proton marks them both deprecated and still answers a request that has neither, so the assertion is about what
     * this client sends rather than what the server needs: the signature is over that block's plaintext and the token is
     * derived from the revision's own content key, which is why a service that checks them would accept these.
     */
    @Test
    fun aStreamedWriteSignsEveryBlockItAsksAPlaceFor() = runTest {
        server.remembersWrites = true
        val (gateway, backend) = connectedBackend()
        val content = ByteArray(ProtonDriveUpload.BLOCK_SIZE + 5) { (it % 251).toByte() }

        val sink = gateway.openSink("photos/signed.bin")
        try {
            sink.write(content, 0, content.size)
        } finally {
            sink.close()
        }

        val asked = server.requestsTo("/drive/blocks")
            .map { Json.parseToJsonElement(it.body).jsonObject.getValue("BlockList").jsonArray }
        assertEquals(2, asked.size, "a block is asked for when it fills, so a 4 MiB-and-a-bit file asks twice")
        val blocks = asked.flatten().map { it.jsonObject }
        assertEquals(
            listOf(1, 2),
            blocks.map { it.getValue("Index").jsonPrimitive.int },
            "blocks are numbered from 1 as both reference clients number them",
        )
        for (block in blocks) {
            assertTrue(
                block.getValue("EncSignature").jsonPrimitive.content.isNotEmpty(),
                "a place request carries the armored signature of the block it names",
            )
            assertTrue(
                block.getValue("Verifier").jsonObject.getValue("Token").jsonPrimitive.content.isNotEmpty(),
                "a place request carries the verifier token of the block it names",
            )
        }
        assertContentEquals(content, backend.read("photos/signed.bin"))
    }

    @Test
    fun anAbandonedCreateDeletesItsDraftAndTheNodeItMade() = runTest {
        val (gateway, _) = connectedBackend()

        val sink = gateway.openSink("photos/abandoned-node.txt")
        sink.write("half a file".encodeToByteArray(), 0, 6)
        sink.abort()

        val deletes = server.requests.filter { it.method == "DELETE" }.map { it.path }
        assertTrue(
            deletes.any { Regex("/drive/v2/volumes/[^/]+/files/[^/]+/revisions/[^/]+").matches(it) },
            "an abandoned create deletes the draft revision it opened, not only its bytes: $deletes",
        )
        assertTrue(
            deletes.any { Regex("/drive/v2/volumes/[^/]+/files/[^/]+$").matches(it) },
            "and the node whose name no committed revision ever listed: $deletes",
        )
    }

    @Test
    fun anAbandonedReviseKeepsTheRevisionThatWasThere() = runTest {
        val (gateway, backend) = connectedBackend()
        val before = backend.read("photos/wattsync-report.txt")

        val sink = gateway.openSink("photos/wattsync-report.txt")
        sink.write("half a file".encodeToByteArray(), 0, 6)
        sink.abort()

        assertContentEquals(
            before,
            backend.read("photos/wattsync-report.txt"),
            "an abandoned revise deletes its own draft, so the file still reads as the version it had",
        )
        assertEquals(
            1,
            server.requests.count { it.method == "DELETE" },
            "a revise deletes the draft revision alone: the node was there before this write and stays",
        )
    }

    /**
     * A file of three blocks, streamed and then written whole, commits the same file.
     *
     * Both writes go to the same path so the second is a revise of the first, which is what makes the comparison mean
     * something: a revise keeps the file's own session key, so the two writers encrypt one file with one key.
     *
     * The block digests are *not* comparable, and that is a property of the scheme rather than of the code: each block is
     * sealed with a fresh nonce, so the same plaintext under the same key is a different ciphertext every time, and the
     * digest the manifest covers is over the ciphertext. What a test can hold equal is the plaintext the attributes
     * declare and the file a reader gets back, so that is what this asserts — and it asserts the number of place requests
     * the two writers make, because that is the difference streaming is supposed to show.
     */
    @Test
    fun aStreamedThreeBlockWriteCommitsWhatTheWholeFileWriteCommits() = runTest {
        server.remembersWrites = true
        val (gateway, backend) = connectedBackend()
        val content = ByteArray(ProtonDriveUpload.BLOCK_SIZE * 2 + 7) { (it % 251).toByte() }

        val sink = gateway.openSink("photos/same.bin")
        try {
            var offset = 0
            while (offset < content.size) {
                val length = minOf(ProtonDriveUpload.BLOCK_SIZE / 2, content.size - offset)
                sink.write(content, offset, length)
                offset += length
            }
        } finally {
            sink.close()
        }

        val linkId = gateway.node("photos/same.bin")!!.uid

        fun JsonObject.blockHashes(): List<String> =
            getValue("Blocks").jsonArray.map { it.jsonObject.getValue("Hash").jsonPrimitive.content }

        fun JsonObject.revisionId(): String = getValue("ID").jsonPrimitive.content

        val streamed = server.activeRevisionOf(linkId) ?: error("the streamed write committed no revision")
        assertEquals(
            3,
            streamed.blockHashes().size,
            "two blocks of 4 MiB and one of 7 bytes is three blocks",
        )
        assertEquals(
            content.size.toLong(),
            backend.metadata("photos/same.bin").sizeBytes,
            "the size the streamed write declared is the size the tree reports",
        )
        assertContentEquals(content, backend.read("photos/same.bin"))

        gateway.upload("photos/same.bin", content)

        val held = server.activeRevisionOf(linkId) ?: error("the whole-file write committed no revision")
        assertTrue(
            streamed.revisionId() != held.revisionId(),
            "the second write is a new revision of the same file rather than a reuse of the first",
        )
        assertEquals(
            held.blockHashes().size,
            streamed.blockHashes().size,
            "the same bytes are the same number of blocks, whichever writer cut them",
        )
        assertEquals(
            content.size.toLong(),
            backend.metadata("photos/same.bin").sizeBytes,
            "and the whole-file write declares the same size",
        )
        assertContentEquals(content, backend.read("photos/same.bin"))

        fun asksFor(revision: JsonObject): List<List<Int>> = server.requestsTo("/drive/blocks")
            .map { Json.parseToJsonElement(it.body).jsonObject }
            .filter { it.getValue("RevisionID").jsonPrimitive.content == revision.revisionId() }
            .map { body -> body.getValue("BlockList").jsonArray.map { it.jsonObject.getValue("Index").jsonPrimitive.int } }

        assertEquals(
            listOf(listOf(1), listOf(2), listOf(3)),
            asksFor(streamed),
            "a streamed write asks for a block's place when it has one to send, which a buffered implementation would not",
        )
        assertEquals(
            listOf(listOf(1, 2, 3)),
            asksFor(held),
            "a write that holds the file asks once for every block it has",
        )
    }

    /**
     * A write that fails on its second block leaves nothing a caller can find.
     *
     * The first block was encrypted and accepted, so the service holds a draft and one stored block: the draft is deleted
     * and, because the write created the node, so is the name — which is the rule #253 asks for, on the failure path
     * rather than on a caller's `abort`.
     */
    @Test
    fun aFailureInTheSecondBlockLeavesNothingListedAndNoDraft() = runTest {
        val (gateway, _) = connectedBackend()
        val sink = gateway.openSink("photos/failed-midway.bin")
        val block = ByteArray(ProtonDriveUpload.BLOCK_SIZE) { (it % 97).toByte() }

        try {
            sink.write(block, 0, block.size)
            server.failNextStatus = 400
            assertFailsWith<BackendException> { sink.write(block, 0, block.size) }
        } finally {
            sink.abort()
        }

        assertNull(
            gateway.node("photos/failed-midway.bin"),
            "a create that failed before its commit leaves no name in the tree",
        )
        assertEquals(
            2,
            server.requests.count { it.method == "DELETE" },
            "the draft revision is deleted, and the node the draft created with it",
        )
    }

    @Test
    fun aStreamedReadAgreesWithTheWholeFileRead() = runTest {
        val (gateway, backend) = connectedBackend()

        val whole = backend.read("photos/wattsync-report.txt")
        val stream = gateway.openSource("photos/wattsync-report.txt")
        val collected = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(3)
        try {
            while (true) {
                val read = stream.read(buffer, 0, buffer.size)
                if (read <= 0) break
                collected.write(buffer, 0, read)
            }
        } finally {
            stream.close()
        }

        assertContentEquals(
            whole,
            collected.toByteArray(),
            "a three-byte buffer asks the stream for the file the same way a copy would, and it answers the same bytes",
        )
    }

    @Test
    fun aDownloadDecryptsTheFileTheRevisionDescribes() = runTest {
        val (_, backend) = connectedBackend()

        val bytes = backend.read("photos/wattsync-report.txt")

        assertContentEquals("hello world".encodeToByteArray(), bytes)
        assertEquals(
            listOf(
                "/drive/v2/volumes/volume-1/files/report-link/revisions/revision-1",
                "/drive/blocks/block-0",
            ),
            server.requests.map { it.path }
                .filter { it.startsWith("/drive/v2/volumes/volume-1/files") || it.startsWith("/drive/blocks") },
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
            listOf("photos/wattsync-report.txt"),
            page.changes.filterIsInstance<Change.Updated>().map { it.path },
            "the metadata event names a path the index already holds, so the run reads it as a node whose metadata moved " +
                "rather than as a node that arrived somewhere else",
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
                cipher = cipher,
                signatureAddress = address,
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
            cipher = cipher,
            signatureAddress = address,
        )

        assertFailsWith<ProtonKeyException> { broken.connect() }
        assertFalse(broken.connected, "a failed connect must leave nothing half-open")
    }
}
