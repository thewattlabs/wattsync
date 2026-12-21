package wattsync.core.webdav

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
import wattsync.core.net.RetryPolicy
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException

/**
 * The shared policy, adopted by WebDAV.
 *
 * A Nextcloud behind a proxy answers 429 or 503 with a `Retry-After` when it is busy, and until now the run
 * simply failed. Every method WebDAV uses is safe to repeat, so what is measured here is that a refusal is
 * waited out rather than reported, that the wait is the server's own where it gives one, and that a status
 * which is an answer about the request is not repeated at all.
 */
class WebDavRetryTest {

    private lateinit var server: MockWebDavServer
    private lateinit var client: HttpClient

    @BeforeTest
    fun setup() {
        server = MockWebDavServer()
        client = HttpClient(CIO)
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    private fun backend(
        waits: MutableList<Long> = mutableListOf(),
        policy: RetryPolicy = RetryPolicy(jitter = 0.0),
    ) = WebDavBackend(
        client,
        "http://127.0.0.1:${server.port}/dav",
        allowInsecureConnection = true,
        retry = policy,
        retrySleep = { waits += it },
    )

    @Test
    fun aThrottledWriteIsWaitedOutAndThenSucceeds() = runTest {
        val waits = mutableListOf<Long>()
        val backend = backend(waits)
        server.scriptedAnswers["/dav/hello.txt"] = mutableListOf(
            MockWebDavServer.ScriptedAnswer(429, retryAfter = "2"),
        )

        backend.write("hello.txt", "world".encodeToByteArray())
        val attempts = server.requests.count { it == "/dav/hello.txt" }

        assertContentEquals("world".encodeToByteArray(), backend.read("hello.txt"))
        assertEquals(listOf(2_000L), waits, "the wait was not the Retry-After the server asked for")
        assertEquals(2, attempts, "the write was not retried exactly once")
    }

    @Test
    fun aRetriedReadReturnsTheBytesRatherThanTheRefusal() = runTest {
        val backend = backend()
        backend.write("notes.txt", "kept".encodeToByteArray())
        server.scriptedAnswers["/dav/notes.txt"] = mutableListOf(
            MockWebDavServer.ScriptedAnswer(503),
        )

        assertContentEquals("kept".encodeToByteArray(), backend.read("notes.txt"))
    }

    @Test
    fun aWaitedOutRefusalFallsBackToThePolicysOwnBackoff() = runTest {
        val waits = mutableListOf<Long>()
        val backend = backend(waits, RetryPolicy(attempts = 3, jitter = 0.0))
        server.scriptedAnswers["/dav/busy.txt"] = mutableListOf(
            MockWebDavServer.ScriptedAnswer(503),
            MockWebDavServer.ScriptedAnswer(502),
        )

        backend.write("busy.txt", "x".encodeToByteArray())

        assertEquals(listOf(400L, 800L), waits, "a refusal without Retry-After did not use the backoff")
    }

    @Test
    fun aRefusalThatNeverClearsFailsTheOperationInsteadOfHanging() = runTest {
        val backend = backend(policy = RetryPolicy(attempts = 3, jitter = 0.0))
        server.scriptedAnswers["/dav/doomed.txt"] = MutableList(10) {
            MockWebDavServer.ScriptedAnswer(500)
        }

        val failure = assertFailsWith<BackendException> {
            backend.write("doomed.txt", "x".encodeToByteArray())
        }

        assertTrue(failure.message!!.contains("500"), failure.message)
        assertEquals(3, server.requests.count { it == "/dav/doomed.txt" }, "the attempts were not bounded")
    }

    @Test
    fun anAnswerAboutTheRequestIsNotRepeated() = runTest {
        val backend = backend()
        server.deniedPaths += "/dav/forbidden.txt"

        assertFailsWith<BackendException> { backend.write("forbidden.txt", "x".encodeToByteArray()) }

        assertEquals(
            1,
            server.requests.count { it == "/dav/forbidden.txt" },
            "a 403 was repeated, which only spends the account's quota",
        )
    }

    @Test
    fun anAbsentPathIsStillNotFoundRatherThanRetried() = runTest {
        val backend = backend()

        assertFailsWith<NotFoundException> { backend.read("missing.txt") }

        assertEquals(1, server.requests.count { it == "/dav/missing.txt" })
    }

    @Test
    fun aDateFormRetryAfterIsHonouredWhenTheCallerSuppliesAClock() = runTest {
        val waits = mutableListOf<Long>()
        val backend = WebDavBackend(
            client,
            "http://127.0.0.1:${server.port}/dav",
            allowInsecureConnection = true,
            retry = RetryPolicy(jitter = 0.0),
            retrySleep = { waits += it },
            wallClockMillis = { NOW },
        )
        server.scriptedAnswers["/dav/dated.txt"] = mutableListOf(
            MockWebDavServer.ScriptedAnswer(429, retryAfter = "Tue, 14 Nov 2023 22:13:25 GMT"),
        )

        backend.write("dated.txt", "x".encodeToByteArray())

        assertEquals(listOf(5_000L), waits, "a date-form Retry-After was not turned into a wait")
    }

    private companion object {
        /** 2023-11-14T22:13:20Z, five seconds before the date the test answers with. */
        const val NOW = 1_700_000_000_000L
    }
}
