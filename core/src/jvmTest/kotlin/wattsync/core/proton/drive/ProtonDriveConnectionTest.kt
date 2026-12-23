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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource
import wattsync.core.spi.exists

/**
 * From a session and an unlocked address key to a backend: the one order the pieces were never assembled in.
 *
 * Two things are measured. That the account's own drive is *chosen* rather than assumed — a list with no main share, or
 * a main share whose root is a file, is refused with a reason instead of being mounted — and that the assembled
 * connection reads the recorded tree end to end, which is what an app gets by calling this and nothing else.
 */
class ProtonDriveConnectionTest {

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient
    private lateinit var ring: JniProtonKeyring

    private val address = "wattsync@example.com"

    private val identity = ProtonIdentity(semver = "0.1.0")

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

    private fun signer(): ProtonKeyHandle = ring.unlock(
        tree.getValue("address").jsonObject.getValue("lockedKey").jsonPrimitive.content.encodeToByteArray(),
        tree.getValue("address").jsonObject.getValue("passphrase").jsonPrimitive.content.encodeToByteArray(),
    )

    private fun share(
        shareId: String = "share-1",
        type: Int = SHARE_TYPE_MAIN,
        linkType: Int = LINK_TYPE_FOLDER,
        flags: Int = PRIMARY_SHARE_FLAG,
    ) = ProtonShareDto(
        shareId = shareId,
        type = type,
        linkId = "root-link",
        linkType = linkType,
        volumeId = "volume-1",
        flags = flags,
    )

    @Test
    fun anAccountWithASessionAndAnAddressKeyHasABackend() = runTest {
        val connection = transport().openDrive(ring, JniProtonContentCipher(), signer(), address)

        assertEquals("share-1", connection.share.shareId)
        assertEquals("root-link", connection.share.linkId, "the share's root link is what the tree hangs from")
        assertEquals("volume-1", connection.volumeId, "the cursor a feed keeps belongs to this volume")
        assertEquals(
            listOf("photos", "photos/wattsync-report.txt"),
            connection.backend.list("").map { it.path },
            "the assembled connection is a backend: the recorded tree lists through it",
        )
        assertTrue(connection.backend.exists("photos/wattsync-report.txt"))
        connection.close()
    }

    @Test
    fun theMainShareIsChosenByTypeRatherThanByPosition() {
        val main = mainShareOf(
            listOf(
                share(shareId = "device", type = 3, flags = 0),
                share(shareId = "mine", flags = 0),
                share(shareId = "shared", type = 2, flags = 0),
            ),
        )

        assertEquals("mine", main.shareId)
    }

    @Test
    fun severalMainsAreDecidedByThePrimaryFlag() {
        assertEquals(
            "preferred",
            mainShareOf(listOf(share(shareId = "other", flags = 0), share(shareId = "preferred"))).shareId,
        )
        assertEquals(
            "other",
            mainShareOf(listOf(share(shareId = "other", flags = 0))).shareId,
            "the flag decides between mains, and is not required of one",
        )
    }

    @Test
    fun aShareThatIsNotTheAccountMainDriveIsNotMounted() {
        val failure = assertFailsWith<ProtonDriveError.NotFound> {
            mainShareOf(listOf(share(type = 2, flags = 0), share(type = 3, flags = 0)))
        }

        assertTrue(
            failure.message.orEmpty().contains("main drive"),
            "the refusal says which drive is missing rather than which share it wanted: ${failure.message.orEmpty()}",
        )
    }

    @Test
    fun aMainShareWhoseRootIsAFileIsNotATree() {
        assertFailsWith<ProtonDriveError.NotFound> { mainShareOf(listOf(share(linkType = 2))) }
    }

    @Test
    fun aLockedMainShareIsRefusedRatherThanMountedEmpty() = runTest {
        server.shareLocked = true

        val failure = assertFailsWith<ProtonKeyException> {
            transport().openDrive(ring, JniProtonContentCipher(), signer(), address)
        }

        assertTrue(
            failure.message.orEmpty().contains("locked"),
            "a locked share is a key this client cannot open, and it says so: ${failure.message.orEmpty()}",
        )
    }
}
