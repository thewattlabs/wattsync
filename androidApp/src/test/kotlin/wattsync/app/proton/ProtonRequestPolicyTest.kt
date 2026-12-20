package wattsync.app.proton

import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import me.proton.drive.sdk.SdkHttpRequest
import me.proton.drive.sdk.SdkHttpRequestType
import me.proton.drive.sdk.SdkHttpResponse

/**
 * The session-retry rule, measured without a server: what is being tested is when a request may be
 * replayed and what the SDK is left holding when it may not.
 */
class ProtonRequestPolicyTest {

    private class TrackingStream : InputStream() {
        var closed = false
            private set

        override fun read(): Int = -1

        override fun close() {
            closed = true
        }
    }

    private class Sessions(
        private var currentSession: ProtonSession,
        private val refreshed: ProtonSession?,
    ) : ProtonSessionSource {
        var currentCalls = 0
            private set
        var refreshCalls = 0
            private set

        override suspend fun current(): ProtonSession {
            currentCalls++
            return currentSession
        }

        override suspend fun refresh(): ProtonSession? {
            refreshCalls++
            return refreshed
        }
    }

    private class Transport(private val responses: MutableList<SdkHttpResponse>) : ProtonTransport {
        val headersSeen = mutableListOf<Map<String, String>>()

        override suspend fun send(request: SdkHttpRequest, headers: Map<String, String>): SdkHttpResponse {
            headersSeen += headers
            return responses.removeAt(0)
        }
    }

    private fun request(body: ByteArray? = null) = SdkHttpRequest(
        type = SdkHttpRequestType.API,
        method = "GET",
        url = "https://drive.proton.me/api/drive/v1/nodes",
        headers = emptyMap(),
        body = body?.let { ByteArrayInputStream(it) },
        contentLength = body?.size?.toLong() ?: -1L,
    )

    private fun response(status: Int) = SdkHttpResponse(
        statusCode = status,
        headers = emptyMap(),
        body = TrackingStream(),
    )

    private val initial = ProtonSession("user-1", mapOf("x-pm-uid" to "user-1", "Authorization" to "Bearer one"))
    private val renewed = ProtonSession("user-1", mapOf("x-pm-uid" to "user-1", "Authorization" to "Bearer two"))

    @Test
    fun aSuccessfulRequestIsSentOnceAndNeverRefreshes() = runBlocking {
        val sessions = Sessions(initial, renewed)
        val transport = Transport(mutableListOf(response(200)))

        val result = ProtonRequestPolicy(sessions, transport).execute(request())

        assertEquals(200, result.statusCode)
        assertEquals(1, transport.headersSeen.size)
        assertEquals(initial.headers, transport.headersSeen.single())
        assertEquals(0, sessions.refreshCalls)
    }

    @Test
    fun anExpiredSessionIsRefreshedAndTheRequestReplayedOnce() = runBlocking {
        val sessions = Sessions(initial, renewed)
        val abandoned = response(401)
        val accepted = response(200)
        val transport = Transport(mutableListOf(abandoned, accepted))

        val result = ProtonRequestPolicy(sessions, transport).execute(request())

        assertSame(accepted, result)
        assertEquals(listOf(initial.headers, renewed.headers), transport.headersSeen)
        assertEquals(1, sessions.refreshCalls)
        assertTrue((abandoned.body as TrackingStream).closed, "the abandoned response must be closed")
    }

    @Test
    fun aRequestWithABodyIsNotReplayedBecauseItsStreamCannotBeRewound() = runBlocking {
        val sessions = Sessions(initial, renewed)
        val rejected = response(401)
        val transport = Transport(mutableListOf(rejected))

        val result = ProtonRequestPolicy(sessions, transport).execute(request(body = byteArrayOf(1, 2, 3)))

        assertEquals(401, result.statusCode)
        assertEquals(1, transport.headersSeen.size)
        assertEquals(0, sessions.refreshCalls, "a body would be replayed truncated, so it must not be")
        assertFalse((rejected.body as TrackingStream).closed, "the SDK still owns this response")
    }

    @Test
    fun aSessionThatCannotBeRefreshedLeavesThe401ToTheSdk() = runBlocking {
        val sessions = Sessions(initial, refreshed = null)
        val rejected = response(401)
        val transport = Transport(mutableListOf(rejected))

        val result = ProtonRequestPolicy(sessions, transport).execute(request())

        assertSame(rejected, result)
        assertEquals(1, transport.headersSeen.size)
        assertEquals(1, sessions.refreshCalls)
    }

    @Test
    fun aServerErrorIsNotRetriedBecauseTheSdkOwnsThatDecision() = runBlocking {
        val sessions = Sessions(initial, renewed)
        val transport = Transport(mutableListOf(response(503)))

        val result = ProtonRequestPolicy(sessions, transport).execute(request())

        assertEquals(503, result.statusCode)
        assertEquals(1, transport.headersSeen.size)
        assertEquals(0, sessions.refreshCalls)
    }
}
