package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The one header every Proton request must carry, read off the requests themselves.
 *
 * The requests are answered in-process, against the real production base URL rather than a loopback
 * address: nothing reaches the network, and what comes out is what the client would send.
 */
class ProtonAppVersionHeaderTest {

    private val urls = mutableListOf<String>()
    private val identities = mutableListOf<List<String>>()

    private val engine = MockEngine { request ->
        urls += request.url.toString()
        identities += request.headers.getAll(PROTON_APP_VERSION_HEADER) ?: emptyList()
        respond(
            content = """{"Code":1000}""",
            headers = headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }

    private val http = HttpClient(engine)

    private val session = ProtonSession(
        userId = "user-id-1",
        uid = "uid-1",
        accessToken = "access-token-1",
        refreshToken = "refresh-token-1",
        scope = "full",
    )

    private val identity = ProtonIdentity(semver = "1.2.3", buildSuffix = "abc123f")

    @Test
    fun everyDocumentedRequestCarriesTheIdentityExactlyOnce() {
        val client = ProtonCoreClient(http, identity, ProtonEndpoints.MAIL)

        runBlocking {
            client.userKeys(session)
            client.keySalts(session)
            client.addresses(session)
            client.publicKeys(session, "other@example.com")
        }

        assertEquals(4, identities.size)
        for (values in identities) {
            assertEquals(listOf(identity.appVersion()), values)
        }
        assertTrue(urls.all { it.startsWith(ProtonEndpoints.MAIL) }, urls.toString())
        assertTrue(urls.all { ProtonEndpoints.isOfficial(it) }, urls.toString())
    }

    @Test
    fun theIdentityIsTheOneTheBuildClaimsInProtonsGrammar() {
        ProtonCoreClient(http, identity, ProtonEndpoints.MAIL).let { client ->
            runBlocking { client.userKeys(session) }
        }

        val header = identities.single().single()

        assertEquals("external-drive-wattsync@1.2.3-stable+abc123f", header)
        assertTrue(Regex(ProtonIdentity.GRAMMAR).matches(header), "not in Proton's grammar: $header")
    }
}
