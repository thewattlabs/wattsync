package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import wattsync.core.net.RetryPolicy
import wattsync.core.net.RetryableHttpFailure
import wattsync.core.net.parseRetryAfter
import wattsync.core.net.retrying
import java.security.MessageDigest
import java.util.Base64

/**
 * The Drive mock answers what the fixtures say, and fails the way Proton fails.
 *
 * Nothing here is a client: there is no Proton client in the tree yet (#115). What is measured is that the
 * harness can produce the cases that client will have to survive — a page it has to walk, a rate limit that
 * names its own wait, a session that expired once, a cursor too old to resume, a block whose bytes do not match
 * the digest its revision declares, and a request that forgot the header Proton blocks versions over.
 */
class MockProtonDriveServerTest {

    private lateinit var server: MockProtonDriveServer
    private lateinit var client: HttpClient

    private val appVersion = "external-drive-wattsync@0.1.0-android+abcdef1"

    @BeforeTest
    fun setUp() {
        server = MockProtonDriveServer()
        client = HttpClient(CIO)
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    private suspend fun get(path: String): io.ktor.client.statement.HttpResponse = client.get("${server.baseUrl}$path") {
        header("x-pm-appversion", appVersion)
        header("Authorization", "Bearer access-token-1")
    }

    private suspend fun post(
        path: String,
        body: String,
    ): io.ktor.client.statement.HttpResponse = client.post("${server.baseUrl}$path") {
        header("x-pm-appversion", appVersion)
        header("Authorization", "Bearer access-token-1")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    @Test
    fun everyAnswerCarriesTheAppVersionTheClientSent() = runTest {
        get("/drive/shares")

        assertEquals(emptyList(), server.missingAppVersion, "a request arrived without x-pm-appversion")
        assertEquals(appVersion, server.requests.single().header("x-pm-appversion"))
    }

    @Test
    fun aRequestWithoutTheAppVersionIsRefusedTheWayProtonRefusesIt() = runTest {
        val response = client.get("${server.baseUrl}/drive/shares")

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(5001, body["Code"]!!.jsonPrimitive.int, "Proton's code for a missing app version")
        assertEquals(listOf("/drive/shares"), server.missingAppVersion)
    }

    @Test
    fun aFoldersChildrenAreAnsweredAsIdsAndTheWalkEndsWhereTheAnchorSays() = runTest {
        val first = Json.parseToJsonElement(get("/drive/v2/volumes/volume-1/folders/root-link/children").bodyAsText())
            .jsonObject
        val ids = first["LinkIDs"]!!.jsonArray.map { it.jsonPrimitive.content }

        assertEquals(listOf("photos-link"), ids, "a listing names ids; the bodies come from the call below")
        assertEquals(
            false,
            first["More"]!!.jsonPrimitive.boolean,
            "the root has one child in the fixture, so that page is the last",
        )
        assertTrue(first["AnchorID"] is JsonNull, "no more pages means no anchor to ask from")
    }

    @Test
    fun oneCallAnswersTheBodiesOfEveryLinkItIsAskedFor() = runTest {
        val details = Json.parseToJsonElement(
            post("/drive/v2/volumes/volume-1/links", """{"LinkIDs":["photos-link","report-link","gone-link"]}""")
                .bodyAsText(),
        ).jsonObject["Links"]!!.jsonArray.map { it.jsonObject }

        assertEquals(
            listOf("photos-link", "report-link"),
            details.map { it["Link"]!!.jsonObject["LinkID"]!!.jsonPrimitive.content },
            "a link the service cannot answer for is absent rather than invented",
        )
        val folder = details.first()
        assertTrue(
            folder["Folder"]!!.jsonObject["NodeHashKey"]!!.jsonPrimitive.content.startsWith("-----BEGIN PGP MESSAGE-----"),
            "a folder's part carries the key its children's names hash under",
        )
        val file = details.last()
        assertEquals(
            "revision-1",
            file["File"]!!.jsonObject["ActiveRevision"]!!.jsonObject["RevisionID"]!!.jsonPrimitive.content,
            "a file's part names the revision it is current by, and no blocks with it",
        )
        assertTrue(
            file["Link"]!!.jsonObject["NameHash"]!!.jsonPrimitive.content.isNotEmpty(),
            "a name's hash travels with the link, which is what a listing is checked against",
        )
    }

    @Test
    fun aLinksChildrenAreOnlyTheLinksWhoseParentItIs() = runTest {
        val photos = Json.parseToJsonElement(
            get("/drive/v2/volumes/volume-1/folders/photos-link/children").bodyAsText(),
        ).jsonObject["LinkIDs"]!!.jsonArray

        assertEquals(listOf("report-link"), photos.map { it.jsonPrimitive.content }, "the one file the folder holds")

        val child = Json.parseToJsonElement(
            post("/drive/v2/volumes/volume-1/links", """{"LinkIDs":["report-link"]}""").bodyAsText(),
        ).jsonObject["Links"]!!.jsonArray.single().jsonObject

        assertEquals("photos-link", child["Link"]!!.jsonObject["ParentLinkID"]!!.jsonPrimitive.content)
        assertEquals(2, child["Link"]!!.jsonObject["Type"]!!.jsonPrimitive.int, "a file, not a folder")
    }

    @Test
    fun aBlockServesTheBytesItsDigestDescribes() = runTest {
        val revision = Json.parseToJsonElement(
            get("/drive/v2/volumes/volume-1/files/report-link/revisions/revision-1").bodyAsText(),
        ).jsonObject["Revision"]!!.jsonObject
        val block = revision["Blocks"]!!.jsonArray.single().jsonObject

        val bytes = get(block["BareURL"]!!.jsonPrimitive.content.removePrefix("/api")).bodyAsBytes()
        val digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

        assertEquals(block["Hash"]!!.jsonPrimitive.content, digest, "the block does not match its digest")
    }

    @Test
    fun aCorruptedBlockNoLongerMatchesItsDigest() = runTest {
        server.corruptBlock = true

        val bytes = get("/drive/blocks/block-0").bodyAsBytes()
        val digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

        assertNotEquals(server.fixtures.blocks.single().digest, digest)
    }

    @Test
    fun aRateLimitWithoutARetryAfterStillRecoversThroughThePolicy() = runTest {
        server.failNextStatus = 429
        val waits = mutableListOf<Long>()

        val body = retrying(
            policy = RetryPolicy(attempts = 3, initialDelay = 1.milliseconds),
            sleep = { waits += it },
        ) {
            val response = get("/drive/shares")
            if (response.status.value == 429) throw RetryableHttpFailure(response.status.value)
            response.bodyAsText()
        }

        assertTrue(body.contains("\"Shares\""))
        assertEquals(1, waits.size, "one retry, one wait")
    }

    @Test
    fun aRateLimitThatNamesItsWaitIsObeyedRatherThanBackedOff() = runTest {
        server.failNextStatus = 429
        server.failNextRetryAfterSeconds = 2
        val waits = mutableListOf<Long>()

        retrying(
            policy = RetryPolicy(attempts = 2, initialDelay = 1.milliseconds),
            sleep = { waits += it },
        ) {
            val response = get("/drive/shares")
            if (response.status.value == 429) {
                val retryAfter = response.headers["Retry-After"]
                throw RetryableHttpFailure(
                    code = response.status.value,
                    retryAfter = parseRetryAfter(retryAfter, System.currentTimeMillis()),
                )
            }
            response.bodyAsText()
        }

        assertEquals(2000, waits.single(), "the server said two seconds, so the client waits two seconds")
    }

    @Test
    fun anExpiredSessionIsAnsweredOnceAndThenNotAgain() = runTest {
        server.expireSessionTimes = 1

        val first = get("/drive/shares")
        val second = get("/drive/shares")

        assertEquals(HttpStatusCode.Unauthorized, first.status)
        assertEquals(HttpStatusCode.OK, second.status)
        val body = Json.parseToJsonElement(first.bodyAsText()).jsonObject
        assertEquals(10013, body["Code"]!!.jsonPrimitive.int, "Proton's code for a token that no longer works")
    }

    @Test
    fun aCursorTooOldToResumeAsksForAResyncInsteadOfRejecting() = runTest {
        val stale = Json.parseToJsonElement(
            get("/drive/v2/volumes/volume-1/events/0").bodyAsText(),
        ).jsonObject

        assertEquals(true, stale["Refresh"]!!.jsonPrimitive.boolean, "Refresh is how Proton says 'walk the tree again'")
        assertEquals(0, stale["Events"]!!.jsonArray.size)

        val resumed = Json.parseToJsonElement(
            get("/drive/v2/volumes/volume-1/events/1").bodyAsText(),
        ).jsonObject
        assertEquals(false, resumed["Refresh"]!!.jsonPrimitive.boolean)
        assertEquals(1, resumed["Events"]!!.jsonArray.size)
        assertEquals(true, resumed["More"]!!.jsonPrimitive.boolean, "there is another page after this one")
    }

    @Test
    fun theLatestCursorIsWhereAFirstRunStarts() = runTest {
        val latest = Json.parseToJsonElement(
            get("/drive/volumes/volume-1/events/latest").bodyAsText(),
        ).jsonObject

        assertEquals("3", latest["EventID"]!!.jsonPrimitive.content)
    }

    @Test
    fun anEventNamesTheLinkItTouchedAndNothingAboutIt() = runTest {
        val page = Json.parseToJsonElement(
            get("/drive/v2/volumes/volume-1/events/1").bodyAsText(),
        ).jsonObject
        val event = page["Events"]!!.jsonArray.single().jsonObject
        val link = event["Link"]!!.jsonObject

        assertEquals(1, event["EventType"]!!.jsonPrimitive.int, "a create")
        assertEquals("report-link", link["LinkID"]!!.jsonPrimitive.content)
        assertEquals("photos-link", link["ParentLinkID"]!!.jsonPrimitive.content)
        assertEquals(
            setOf("LinkID", "ParentLinkID", "IsShared", "IsTrashed"),
            link.keys,
            "a light event carries the node's ids and two flags, so the body is a request the client makes for itself",
        )
    }

    @Test
    fun aPathNoFixtureAnswersSaysSoRatherThanAnsweringEmpty() = runTest {
        val missing = get("/drive/nowhere")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(2001, Json.parseToJsonElement(missing.bodyAsText()).jsonObject["Code"]!!.jsonPrimitive.int)
    }
}
