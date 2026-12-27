package wattsync.core.sftp

import java.io.File
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import wattsync.core.spi.BackendException
import wattsync.core.spi.copyStream
import wattsync.core.spi.readAll
import wattsync.core.test.ChunkedByteSource

/**
 * The streaming half of the SFTP adapter, over a real session.
 *
 * `SftpBackendConformanceTest` proves a stream and a whole-file transfer agree. What needs a real server is the shape of
 * the two directions: a read holds one `get` for its length, and a write cannot be pushed into JSch at all — it lands in
 * a scratch file on this machine and is uploaded as one `put` at close, which is what "a dropped channel leaves nothing
 * at the final path" has to be measured against.
 */
class SftpStreamTest {

    private val servers = mutableListOf<TestSftpServer>()
    private val backends = mutableListOf<SftpBackend>()

    @AfterTest
    fun tearDown() {
        backends.forEach { backend -> runBlocking { backend.close() } }
        servers.forEach { it.close() }
        backends.clear()
        servers.clear()
    }

    @Test
    fun aThreeMebibyteFileRoundTripsInSixtyFourKiBChunks() = runTest {
        val server = start()
        val backend = open(server)
        val content = ByteArray(3 * 1024 * 1024) { index -> (index % 251).toByte() }
        val scratchBefore = scratchFiles()

        val sink = backend.streaming.openSink("photos/big.bin")
        try {
            copyStream(ChunkedByteSource(content, chunkSize = 64 * 1024), sink)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }

        assertEquals(listOf("photos", "photos/big.bin"), backend.list("").map { it.path })
        assertContentEquals(content, backend.read("photos/big.bin"))
        val source = backend.streaming.openSource("photos/big.bin")
        try {
            assertContentEquals(content, source.readAll(), "the streamed read must give back what was streamed in")
        } finally {
            source.close()
        }
        assertEquals(scratchBefore, scratchFiles(), "an upload must not leave its scratch file on this machine")
    }

    /**
     * The upload that fails for a reason a retry cannot fix.
     *
     * Nothing may be left: not the final path, not a `.wattsync-tmp-*` on the server, not a scratch file here. The
     * repair path in the engines handles a staging file of its own, and this is the transport keeping its side of that
     * promise.
     */
    @Test
    fun aRefusedUploadLeavesNothingAtTheFinalPathAndNoTemporaryFile() = runTest {
        val server = start(RefuseWrites())
        val backend = open(server)
        val scratchBefore = scratchFiles()

        val sink = backend.streaming.openSink("report.bin")
        assertFailsWith<BackendException> {
            try {
                copyStream(ChunkedByteSource(ByteArray(300_000), chunkSize = 64 * 1024), sink)
                sink.close()
            } catch (e: Throwable) {
                sink.abort()
                throw e
            }
        }

        assertEquals(emptyList(), backend.list("").map { it.path }, "a failed upload left something on the server")
        assertEquals(emptyList(), server.root.walkTopDown().filter { it.isFile }.map { it.name }.toList())
        assertEquals(scratchBefore, scratchFiles(), "a failed upload left its scratch file on this machine")
    }

    @Test
    fun anAbortedSinkLeavesNeitherAFileOnTheServerNorAScratchFile() = runTest {
        val server = start()
        val backend = open(server)
        val scratchBefore = scratchFiles()

        val sink = backend.streaming.openSink("half.bin")
        sink.write("half a file".encodeToByteArray(), 0, 11)
        sink.abort()

        assertEquals(emptyList(), backend.list("").map { it.path })
        assertEquals(scratchBefore, scratchFiles())
    }

    @Test
    fun aStreamedSourceOfAFolderIsRefusedBeforeTheStreamIsOpened() = runTest {
        val server = start()
        val backend = open(server)
        backend.createDirectory("photos")

        assertFailsWith<BackendException> { backend.streaming.openSource("photos") }
    }

    private fun start(vararg listeners: SftpEventListener): TestSftpServer =
        TestSftpServer(listeners.toList()).also { servers.add(it) }

    private fun open(server: TestSftpServer): SftpBackend =
        server.backend(server.defaultConfig()).also { backends.add(it) }

    /**
     * The scratch files the sink stages into, which live in the JVM's temporary directory.
     *
     * A test machine runs other tests, so this is the set and not a count: an upload that finished — or gave up —
     * leaves nothing with the sink's prefix behind.
     */
    private fun scratchFiles(): List<String> {
        val directory = File(System.getProperty("java.io.tmpdir"))
        return directory.listFiles { file -> file.name.startsWith("wattsync-sftp-") }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
    }

    /** Fails every write on the server's side, which is an upload no number of attempts can complete. */
    private class RefuseWrites : SftpEventListener {

        override fun writing(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
        ) {
            throw IOException("write refused by the fixture")
        }
    }
}
