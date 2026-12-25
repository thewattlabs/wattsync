package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.IOException
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import wattsync.core.net.RetryPolicy
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException

/**
 * The shared policy, adopted by WebDAV, and the one method that cannot use its blanket classifier.
 *
 * A Nextcloud behind a proxy answers 429 or 503 with a `Retry-After` when it is busy, and until now the run
 * simply failed. What is measured here is that a refusal is waited out rather than reported, that the wait is the
 * server's own where it gives one, and that a status which is an answer about the request is not repeated at all.
 *
 * The cases at the end are `move`, which splits from the rest, and the operations that keep the blanket rule: a rename
 * whose answer was lost is reported instead of repeated into a "not found" for a move that succeeded, a `MOVE` that
 * never left this machine is still retried because nothing can have happened, and `DELETE` and `MKCOL` keep the blanket
 * classifier because a repeat lands on the state the SPI already reads as success.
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

    @Test
    fun aThrottledMoveIsStillWaitedOut() = runTest {
        val backend = backend()
        backend.write("before.txt", "kept".encodeToByteArray())
        server.scriptedAnswers["/dav/before.txt"] = mutableListOf(MockWebDavServer.ScriptedAnswer(503))

        backend.move("before.txt", "after.txt")

        assertEquals(
            2,
            server.methodRequests.count { it == "MOVE /dav/before.txt" },
            "a 503 on a MOVE is an answer that the rename did not happen, so it has to be repeated",
        )
        assertContentEquals("kept".encodeToByteArray(), backend.read("after.txt"))
    }

    /**
     * The failure the stricter gate exists for: the server applied the rename and the answer never arrived.
     *
     * The source is gone from the mock and the retry would find the scripted `404`, which is exactly the run that used
     * to fail with "not found" for a move that had succeeded.
     */
    @Test
    fun aMoveWhoseAnswerWasLostIsReportedRatherThanRepeated() = runTest {
        val backend = backend()
        backend.write("source.txt", "kept".encodeToByteArray())
        server.unansweredMoves += "/dav/source.txt"
        server.scriptedAnswers["/dav/source.txt"] = mutableListOf(MockWebDavServer.ScriptedAnswer(404))

        val failure = assertFailsWith<WebDavOutcomeUnknown> { backend.move("source.txt", "target.txt") }

        assertEquals(
            1,
            server.methodRequests.count { it == "MOVE /dav/source.txt" },
            "the move was repeated into a 404 for a rename that had already succeeded",
        )
        assertContentEquals("kept".encodeToByteArray(), server.files["/dav/target.txt"])
        assertTrue(failure.message!!.contains("MOVE source.txt -> target.txt"), failure.message)
    }

    /**
     * The other half of the gate: a failure that provably happened before anything was sent is still repeated, so a
     * server that is not up yet costs the backoff rather than the run.
     */
    @Test
    fun aMoveThatNeverLeftTheMachineIsStillRetried() = runTest {
        val waits = mutableListOf<Long>()
        val closedPort = ServerSocket(0).use { it.localPort }
        val backend = WebDavBackend(
            client,
            "http://127.0.0.1:$closedPort/dav",
            allowInsecureConnection = true,
            retry = RetryPolicy(attempts = 3, jitter = 0.0),
            retrySleep = { waits += it },
        )

        assertFailsWith<IOException> { backend.move("a.txt", "b.txt") }

        assertEquals(
            listOf(400L, 800L),
            waits,
            "the connection was refused, so nothing was sent, so the move had to be repeated",
        )
    }

    @Test
    fun aThrottledDeleteIsStillRepeated() = runTest {
        val backend = backend()
        backend.write("trash.txt", "gone".encodeToByteArray())
        server.scriptedAnswers["/dav/trash.txt"] = mutableListOf(MockWebDavServer.ScriptedAnswer(503))

        backend.delete("trash.txt", recursive = true)

        assertEquals(
            2,
            server.methodRequests.count { it == "DELETE /dav/trash.txt" },
            "a repeated DELETE answers the 404 the SPI reads as a no-op, so it needs no gate",
        )
        assertFalse(server.files.containsKey("/dav/trash.txt"))
    }

    @Test
    fun aThrottledCreateDirectoryIsStillRepeated() = runTest {
        val backend = backend()
        server.scriptedAnswers["/dav/photos"] = mutableListOf(MockWebDavServer.ScriptedAnswer(503))

        backend.createDirectory("photos")

        assertEquals(
            2,
            server.methodRequests.count { it == "MKCOL /dav/photos" },
            "a repeated MKCOL answers the 405 createDirectory already tolerates, so it needs no gate",
        )
        assertTrue(server.dirs.contains("/dav/photos"))
    }

    private companion object {
        /** 2023-11-14T22:13:20Z, five seconds before the date the test answers with. */
        const val NOW = 1_700_000_000_000L
    }
}
