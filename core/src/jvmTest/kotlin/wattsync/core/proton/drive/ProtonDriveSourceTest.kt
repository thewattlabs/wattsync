package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonDriveSourceException
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.proton.ProtonPathResolver
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource

/**
 * The join of the transport and the keyring, driven end to end: the mock's recorded tree, and the keys Proton's own
 * `driveKeys.ts` produced for it, read through the native keyring.
 */
class ProtonDriveSourceTest {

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

    private fun node(index: Int): JsonObject = tree.getValue("nodes").jsonArray[index].jsonObject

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

    private fun addressKey(): ProtonKeyHandle = ring.unlock(
        text(tree, "address", "lockedKey").encodeToByteArray(),
        text(tree, "address", "passphrase").encodeToByteArray(),
    )

    @Test
    fun aTreeIsListedWithItsNamesDecryptedThroughTheKeyring() = runTest {
        val source = ProtonDriveSource(transport(), ring, addressKey(), shareId = "share-1", rootLinkId = "root-link")

        val root = source.open()
        assertEquals("root-link", root, "the root is the link the share names")

        val folders = source.children(root)
        assertEquals(listOf("photos"), folders.map { it.name })
        assertTrue(folders.single().isDirectory)
        assertEquals("photos-link", folders.single().uid)
        assertNull(
            folders.single().modifiedAtEpochMillis,
            "the real modification time is in XAttr, so a listing answers nothing rather than the upload time",
        )

        val files = source.children("photos-link")
        assertEquals(listOf("wattsync-report.txt"), files.map { it.name })
        assertEquals("report-link", files.single().uid)
        assertEquals(11L, files.single().sizeBytes)
        assertEquals(false, files.single().isDirectory)
    }

    @Test
    fun theListedTreeResolvesToPathsThroughTheExistingResolver() = runTest {
        val source = ProtonDriveSource(transport(), ring, addressKey(), shareId = "share-1", rootLinkId = "root-link")
        val resolver = ProtonPathResolver(ProtonNodeIndex(), source)
        resolver.root(source.open())

        val file = resolver.resolve("/photos/wattsync-report.txt")

        assertEquals("report-link", file?.uid)
        assertEquals(false, file?.isDirectory)
        assertEquals(11L, file?.sizeBytes)
        assertEquals("photos-link", resolver.resolve("/photos")?.uid)
        assertEquals(1, resolver.children("/").size, "the root holds only the photos folder")
    }

    @Test
    fun aFoldersHashKeyIsTheOneItsChildrensNamesAreIndexedUnder() = runTest {
        val source = ProtonDriveSource(transport(), ring, addressKey(), shareId = "share-1", rootLinkId = "root-link")
        source.open()
        source.children("root-link")

        assertEquals(
            text(node(1), "hash"),
            source.nameHash("root-link", text(node(1), "name")),
            "a name is indexed under its parent folder's hash key, and the key never leaves the library",
        )
        assertEquals(
            text(node(2), "hash"),
            source.nameHash("photos-link", text(node(2), "name")),
            "the same holds one level down, with the folder's own hash key",
        )
    }

    @Test
    fun aFolderThatWasNeverReachedIsRefused() = runTest {
        val source = ProtonDriveSource(transport(), ring, addressKey(), shareId = "share-1", rootLinkId = "root-link")
        source.open()

        assertFailsWith<ProtonDriveSourceException> { source.children("photos-link") }
    }

    @Test
    fun aNameThatCannotBeVerifiedIsRefusedRatherThanSkipped() = runTest {
        val signer = addressKey()
        val source = ProtonDriveSource(transport(), ring, signer, shareId = "share-1", rootLinkId = "root-link")
        source.open()
        assertEquals(listOf("photos"), source.children("root-link").map { it.name })

        ring.close(signer)

        val failure = assertFailsWith<ProtonDriveSourceException> { source.children("root-link") }
        assertTrue(
            failure.message.orEmpty().contains("cannot be listed safely"),
            "a name nobody can verify must stop the listing rather than shorten it: ${failure.message}",
        )
    }

    @Test
    fun aLockedShareIsRefusedRatherThanMountedEmpty() = runTest {
        val locked = MockProtonDriveServer(
            MockProtonDriveServer.Fixtures(
                shares = withLockedShare(server.fixtures.shares),
                tree = server.fixtures.tree,
                file = server.fixtures.file,
                events = server.fixtures.events,
            ),
        )
        try {
            val source = ProtonDriveSource(
                transport(baseUrl = locked.baseUrl),
                ring,
                addressKey(),
                shareId = "share-1",
                rootLinkId = "root-link",
            )

            assertFailsWith<ProtonDriveError.Locked> { source.open() }
        } finally {
            locked.close()
        }
    }

    private fun withLockedShare(shares: JsonObject): JsonObject {
        val share = shares.getValue("Share").jsonObject.toMutableMap()
        share["Locked"] = kotlinx.serialization.json.JsonPrimitive(true)
        return JsonObject(shares.toMutableMap().also { it["Share"] = JsonObject(share) })
    }
}
