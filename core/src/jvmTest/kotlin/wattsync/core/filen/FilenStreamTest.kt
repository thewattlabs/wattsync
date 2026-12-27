package wattsync.core.filen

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
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.spi.BackendException
import wattsync.core.spi.copyStream
import wattsync.core.spi.readAll
import wattsync.core.test.ChunkedByteSource

/**
 * filen's 1 MiB chunks, driven through the stream instead of through a buffer.
 *
 * `FilenBackendConformanceTest` proves the two paths agree. What needs a server is the shape the issue asks about: which
 * chunks were uploaded and in what order, which were asked for again on a read, and what a server is left holding when a
 * stream dies at the third chunk of four.
 */
class FilenStreamTest {

    private lateinit var server: MockFilenServer
    private lateinit var client: HttpClient
    private lateinit var filen: FilenBackend
    private val hasher = MessageDigestHasher()

    @BeforeTest
    fun setup() = runTest {
        server = MockFilenServer()
        client = HttpClient(CIO)
        filen = FilenBackend.connect(
            client,
            JniFilenCrypto(),
            hasher,
            server.email,
            server.password,
            rootPath = "",
            endpoints = FilenEndpoints(
                gateway = listOf(server.url),
                ingest = listOf(server.url),
                egest = listOf(server.url),
            ),
            retry = FilenRetryPolicy.once,
        )
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    @Test
    fun aFourChunkFileIsUploadedOneChunkAtATimeAndReadBackTheSameWay() = runTest {
        val content = ByteArray(3 * CHUNK_BYTES + 17) { index -> (index % 251).toByte() }

        val sink = filen.streaming.openSink("photos/big.bin")
        try {
            copyStream(ChunkedByteSource(content, chunkSize = 64 * 1024), sink)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }

        assertEquals(
            listOf(0, 1, 2, 3),
            server.uploadedChunkIndices,
            "the sink must send each 1 MiB chunk once, in order, and nothing buffered whole",
        )
        assertContentEquals(content, filen.read("photos/big.bin"))

        server.downloadedChunkIndices.clear()
        val source = filen.streaming.openSource("photos/big.bin")
        try {
            assertContentEquals(content, source.readAll(), "the streamed read must give back what was streamed in")
        } finally {
            source.close()
        }
        assertEquals(
            listOf(0, 1, 2, 3),
            server.downloadedChunkIndices,
            "a source must ask for each chunk once, as the caller reaches it",
        )
    }

    /**
     * The digests filen publishes are computed by the stream, not by a buffer, and they have to say the same thing the
     * whole-file path says — that is what a later verify pass compares against.
     */
    @Test
    fun aStreamedUploadPublishesTheSameDigestsAsAWholeFileWrite() = runTest {
        val content = ByteArray(2 * CHUNK_BYTES + 4321) { index -> (index % 97).toByte() }

        filen.write("whole.bin", content)
        val sink = filen.streaming.openSink("streamed.bin")
        try {
            copyStream(ChunkedByteSource(content, chunkSize = 32 * 1024), sink)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }

        val witness = filen.contentWitness
        val whole = filen.list("").first { it.path == "whole.bin" }
        val streamed = filen.list("").first { it.path == "streamed.bin" }
        val wholeDigest = witness.digest(whole)?.value
        val streamedDigest = witness.digest(streamed)?.value

        assertEquals(hasher.blake3Hex(content), wholeDigest, "the whole-file path's own digest changed")
        assertEquals(wholeDigest, streamedDigest, "a streamed upload must publish the whole-file path's digest")
        assertEquals(content.size.toLong(), streamed.sizeBytes)
    }

    /**
     * The failure rule the issue asks to be written down: a stream that dies at the third of four chunks leaves no item
     * in the tree — `/upload/done` is what creates a file — and the chunks already accepted stay on the server
     * unreferenced. Nothing is parked and nothing is listed, so the next run uploads the file again from chunk 0.
     */
    @Test
    fun aStreamThatDiesAtTheThirdChunkLeavesNoFileAndNoChunkItCanPointAt() = runTest {
        val content = ByteArray(3 * CHUNK_BYTES + 17) { index -> (index % 251).toByte() }
        server.failChunkUploadsFrom = 2

        val sink = filen.streaming.openSink("big.bin")
        assertFailsWith<BackendException> {
            try {
                copyStream(ChunkedByteSource(content, chunkSize = 64 * 1024), sink)
                sink.close()
            } catch (e: Throwable) {
                sink.abort()
                throw e
            }
        }

        assertEquals(
            listOf(0, 1),
            server.uploadedChunkIndices.filter { it < 2 },
            "the chunks before the failure are accepted, and the sink must not have sent the rest",
        )
        assertTrue(
            server.uploadedChunkIndices.none { it >= 2 },
            "a failed chunk must not be retried into the same index: ${server.uploadedChunkIndices}",
        )
        assertEquals(emptyList(), filen.list("").filter { !it.isDirectory }.map { it.path })

        server.failChunkUploadsFrom = null
        server.uploadedChunkIndices.clear()
        val retried = filen.streaming.openSink("big.bin")
        try {
            copyStream(ChunkedByteSource(content, chunkSize = 64 * 1024), retried)
            retried.close()
        } catch (e: Throwable) {
            retried.abort()
            throw e
        }
        assertEquals(listOf(0, 1, 2, 3), server.uploadedChunkIndices, "the retry must start at chunk 0")
        assertContentEquals(content, filen.read("big.bin"))
    }

    @Test
    fun anAbortedSinkLeavesNoItemAndHoldsNoLease() = runTest {
        val sink = filen.streaming.openSink("half.bin")
        sink.write("half a file".encodeToByteArray(), 0, 11)
        sink.abort()

        assertEquals(emptyList(), filen.list("").filter { !it.isDirectory }.map { it.path })
        assertEquals(
            listOf("acquire", "release"),
            server.lockOperations,
            "an aborted stream has to hand the drive lock back",
        )
    }

    @Test
    fun aStreamedSourceOfAFolderIsRefusedBeforeAChunkIsAskedFor() = runTest {
        filen.createDirectory("photos")

        assertFailsWith<BackendException> { filen.streaming.openSource("photos") }
        assertEquals(emptyList(), server.downloadedChunkIndices)
    }

    private companion object {
        const val CHUNK_BYTES = 1024 * 1024
    }
}
