package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.net.RetryPolicy
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource

/**
 * The transport against the recorded Drive mock: the answers it has to read, the paging it has to walk, and the failures
 * it has to turn into something a caller can act on.
 */
class ProtonDriveTransportTest {

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient

    private val identity = ProtonIdentity(semver = "0.1.0")

    private val waits = mutableListOf<Long>()

    @BeforeTest
    fun start() {
        server = MockProtonDriveServer()
        http = HttpClient(CIO)
        waits.clear()
    }

    @AfterTest
    fun stop() {
        http.close()
        server.close()
    }

    private fun transport(
        policy: RetryPolicy = RetryPolicy(),
        sessions: ProtonSessionSource = fixedSession(),
    ) = ProtonDriveTransport(
        http = http,
        identity = identity,
        sessions = sessions,
        baseUrl = server.baseUrl,
        policy = policy,
        sleep = { millis -> waits += millis },
    )

    /** A session source whose renewal is scripted, and counted. */
    private class RenewingSessionSource(
        initial: ProtonSession,
        private val onRefresh: () -> ProtonSession?,
    ) : ProtonSessionSource {
        private var session = initial

        /** Every session the transport asked to renew, in order, so the refusal it reported can be checked. */
        val refused = mutableListOf<String>()
        var refreshCalls = 0
            private set

        override suspend fun current(): ProtonSession = session

        override suspend fun refresh(expired: ProtonSession): ProtonSession? {
            refreshCalls += 1
            refused += expired.accessToken
            return onRefresh()?.also { session = it }
        }
    }

    private fun fixedSession(): ProtonSessionSource = object : ProtonSessionSource {
        override suspend fun current(): ProtonSession = session

        override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
    }

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        scope = "drive",
    )

    private fun renewedSession() = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-renewed",
        refreshToken = "refresh-renewed",
        scope = "drive",
    )

    private fun kotlinx.serialization.json.JsonObject.withLinkId(
        id: String,
        parentId: String,
    ) = kotlinx.serialization.json.JsonObject(
        toMutableMap().also { fields ->
            fields["LinkID"] = kotlinx.serialization.json.JsonPrimitive(id)
            fields["ParentLinkID"] = kotlinx.serialization.json.JsonPrimitive(parentId)
        },
    )

    private fun fixture(name: String) = Json.parseToJsonElement(
        java.io.File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/drive/$name.json",
        ).readText(),
    ).jsonObject

    @Test
    fun everyRequestCarriesTheIdentityAndTheSession() = runTest {
        val transport = transport()

        transport.shares()
        transport.link(shareId = "share-1", linkId = "root-link")

        assertTrue(
            server.missingAppVersion.isEmpty(),
            "no request may go out without x-pm-appversion: ${server.missingAppVersion}",
        )
        for (request in server.requests) {
            assertEquals(identity.appVersion(), request.header("x-pm-appversion"))
            assertEquals("uid-1", request.header("x-pm-uid"))
            assertEquals("Bearer access-1", request.header("authorization"))
        }
    }

    @Test
    fun pagesAreConcatenatedInOrderAndALinkIsNeverCountedTwice() = runTest {
        val transport = transport()
        val report = fixture("tree").getValue("Links").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("LinkID").jsonPrimitive.content == "report-link" }
        server.pageSize = 2
        for (index in 1..3) {
            server.extraChildren += report.withLinkId("extra-$index", parentId = "root-link")
        }
        server.extraChildren += report.withLinkId("extra-2", parentId = "root-link")

        val links = transport.links(shareId = "share-1", folderId = "root-link", pageSize = 2)

        assertEquals(
            listOf("photos-link", "extra-1", "extra-2", "extra-3"),
            links.map { it.linkId },
            "links arrive in the order the pages name them, and a link the server repeats is kept once",
        )
        assertEquals(
            listOf("Page=0", "Page=1", "Page=2"),
            server.requestsTo("/drive/shares/share-1/folders/root-link/children")
                .map { it.query.substringBefore('&') },
            "pages are asked for in order, and paging stops at the first page that is not full",
        )
    }

    @Test
    fun aRateLimitIsWaitedOutByTheSharedPolicyRatherThanHere() = runTest {
        val transport = transport()
        server.failNextStatus = 429
        server.failNextRetryAfterSeconds = 2

        val share = transport.share("share-1")

        assertEquals("share-1", share.shareId)
        assertEquals(
            listOf(2000L),
            waits,
            "the server's own Retry-After must be what the policy waits, in milliseconds",
        )
    }

    @Test
    fun aRateLimitThatOutlastsTheAttemptsIsTheTypedRefusal() = runTest {
        val transport = transport(policy = RetryPolicy(attempts = 1))
        server.failNextStatus = 429
        server.failNextRetryAfterSeconds = 1

        val failure = assertFailsWith<ProtonDriveError.RateLimited> {
            transport.share("share-1")
        }

        assertEquals(1000L, failure.retryAfterMillis)
        assertTrue(waits.isEmpty(), "a single attempt waits for nothing")
    }

    @Test
    fun anExpiredSessionIsRenewedOnceAndTheRequestIsSentAgain() = runTest {
        val sessions = RenewingSessionSource(session) { renewedSession() }
        val transport = transport(sessions = sessions)
        server.expireSessionTimes = 1

        val share = transport.share("share-1")

        assertEquals("share-1", share.shareId)
        assertEquals(1, sessions.refreshCalls, "one expiry is one renewal")
        assertEquals(
            listOf("access-1"),
            sessions.refused,
            "the session that was refused is the one the source is asked to renew",
        )
        assertEquals(
            "Bearer access-renewed",
            server.requests.last().header("authorization"),
            "the replay must carry the session that was just issued",
        )
        assertTrue(waits.isEmpty(), "a refused session is renewed, not waited out")
    }

    @Test
    fun aSessionThatCannotBeRenewedIsRefusedWithoutASecondRequest() = runTest {
        val sessions = RenewingSessionSource(session) { null }
        val transport = transport(sessions = sessions)
        server.expireSessionTimes = 1

        assertFailsWith<ProtonDriveError.InvalidSession> {
            transport.share("share-1")
        }

        assertEquals(1, sessions.refreshCalls)
        assertEquals(1, server.requests.size, "a session that cannot be renewed is not replayed")
        assertTrue(waits.isEmpty(), "a refusal is not waited out")
    }

    @Test
    fun aSecondRefusalIsTheAnswerRatherThanTheStartOfALoop() = runTest {
        val sessions = RenewingSessionSource(session) { renewedSession() }
        val transport = transport(sessions = sessions)
        server.expireSessionTimes = 2

        assertFailsWith<ProtonDriveError.InvalidSession> {
            transport.share("share-1")
        }

        assertEquals(
            1,
            sessions.refreshCalls,
            "a token Proton has just issued and refused again is not worth another exchange",
        )
        assertEquals(2, server.requests.size, "one request, one replay, and no third attempt")
    }

    @Test
    fun aCursorTooOldToResumeIsItsOwnRefusal() = runTest {
        val transport = transport()
        val volume = "volume-1"

        val page = transport.events(volume, cursor = "1")
        assertTrue(page.events.isNotEmpty(), "a cursor the fixture knows answers events")
        assertEquals(false, page.needsRefresh)

        val stale = assertFailsWith<ProtonDriveError.CursorInvalid> {
            transport.events(volume, cursor = "0")
        }
        assertEquals("0", stale.cursor)
    }

    @Test
    fun aRevisionAndItsBlocksAreReadAsProtonSendsThem() = runTest {
        val transport = transport()
        val file = fixture("file")

        val revision = transport.revision("share-1", "file-link", "revision-1")

        assertEquals(file.getValue("Revision").jsonObject.getValue("ID").jsonPrimitive.content, revision.revisionId)
        assertEquals(
            file.getValue("Revision").jsonObject.getValue("Blocks").toString().split("\"Index\"").size - 1,
            revision.blocks.size,
        )

        val bytes = transport.block(revision.blocks.first())
        val expected = java.util.Base64.getDecoder().decode(
            file.getValue("BlockContent").jsonObject
                .getValue(revision.blocks.first().index.toString())
                .jsonPrimitive.content,
        )
        assertContentEquals(expected, bytes)
        assertEquals(
            "block-token-0",
            server.requestsTo("/drive/blocks/block-0").single().header("pm-storage-token"),
            "a block is fetched with the token its revision names",
        )
    }

    @Test
    fun aShareAndAFileCarryWhatTheirPropertiesHold() = runTest {
        val transport = transport()

        val share = transport.share("share-1")
        assertEquals(false, share.locked)
        assertTrue(
            share.key.startsWith("-----BEGIN PGP PRIVATE KEY BLOCK-----"),
            "a share key arrives locked, which is what the keyring unlocks",
        )

        val root = transport.links("share-1", "root-link", pageSize = 100).single()
        val folder = transport.link("share-1", "photos-link")
        val file = transport.links("share-1", "photos-link", pageSize = 100).single()

        assertTrue(root.isDirectory, "the share's root is a folder")
        assertTrue(
            folder.folderProperties?.nodeHashKey?.startsWith("-----BEGIN PGP MESSAGE-----") == true,
            "a folder carries the key its children's names are hashed under: $folder",
        )
        assertTrue(
            !file.isDirectory && file.fileProperties?.contentKeyPacket?.isNotEmpty() == true,
            "a file carries the packet its blocks are unlocked with: $file",
        )
    }

    @Test
    fun anAnswerIsTranslatedIntoTheKindACallerActsOn() {
        assertEquals(
            ProtonDriveError.InvalidSession::class,
            ProtonDriveTransport.failureFor(401, null, "/drive/shares")::class,
        )
        assertEquals(
            ProtonDriveError.InvalidSession::class,
            ProtonDriveTransport.failureFor(401, 10013, "/drive/shares")::class,
        )
        assertEquals(
            ProtonDriveError.HumanVerification::class,
            ProtonDriveTransport.failureFor(422, 9001, "/drive/shares")::class,
        )
        assertEquals(
            ProtonDriveError.NotFound::class,
            ProtonDriveTransport.failureFor(404, null, "/drive/shares/x")::class,
        )
        assertTrue(
            ProtonDriveTransport.failureFor(400, 5001, "/drive/shares") is ProtonDriveError.Malformed,
            "a missing app version is this client's mistake, and the message has to say which code said so",
        )
        assertTrue(
            ProtonDriveTransport.failureFor(403, null, "/drive/shares") is ProtonDriveError.ServerFailure,
            "a status with no documented meaning must be reported as it is, not guessed at",
        )
    }
}
