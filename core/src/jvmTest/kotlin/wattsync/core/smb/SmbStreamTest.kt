package wattsync.core.smb

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.spi.BackendException
import wattsync.core.spi.STAGING_SUFFIX
import wattsync.core.spi.copyStream
import wattsync.core.spi.readAll
import wattsync.core.sync.copyInto
import wattsync.core.test.ChunkedByteSource
import wattsync.core.test.FakeBackend
import wattsync.core.test.FakeSmbGateway

/**
 * What the share's own file handles have to do beyond the conformance suite.
 *
 * `SmbBackendConformanceTest` proves a stream agrees with a whole-file read; this is the part the wire adds: a file big
 * enough that the whole-file path would hold it, a handle that is opened once rather than per buffer, and a copy that
 * dies halfway leaving neither a staged file nor a half one under the real name.
 */
class SmbStreamTest {

    private lateinit var gateway: FakeSmbGateway
    private lateinit var smb: SmbBackend

    @BeforeTest
    fun setup() {
        gateway = FakeSmbGateway()
        smb = SmbBackend(config(), gateway)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { smb.close() }
    }

    @Test
    fun aThreeMebibyteFileRoundTripsInSixtyFourKiBChunks() = runTest {
        val content = ByteArray(3 * 1024 * 1024) { index -> (index % 251).toByte() }

        val sink = smb.streaming.openSink("photos/big.bin")
        try {
            copyStream(ChunkedByteSource(content, chunkSize = 64 * 1024), sink)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }

        assertContentEquals(content, smb.read("photos/big.bin"))
        val source = smb.streaming.openSource("photos/big.bin")
        try {
            assertContentEquals(content, source.readAll(), "the streamed read must give back what was streamed in")
        } finally {
            source.close()
        }
        assertEquals(emptyList(), gateway.leftovers(), "a streamed write must not leave a scratch file behind")
    }

    /**
     * One open per stream, not one per buffer.
     *
     * A read that re-opened the file for every 64 KiB would be correct and would cost two requests per buffer on a
     * share, so the assertion is on the number of opens the gateway was asked for.
     */
    @Test
    fun aStreamedSourceOpensTheFileOnceForItsWholeLength() = runTest {
        val content = ByteArray(512 * 1024) { index -> (index % 251).toByte() }
        smb.write("big.bin", content)

        val source = smb.streaming.openSource("big.bin")
        try {
            assertContentEquals(content, source.readAll(bufferBytes = 64 * 1024))
        } finally {
            source.close()
        }

        assertEquals(
            1,
            gateway.operations.count { it.startsWith("openSource") },
            "each buffer re-opened the file: ${gateway.operations}",
        )
    }

    @Test
    fun aStreamedWriteLandsOnThePathItWasGivenAndNowhereElse() = runTest {
        val content = "streamed".encodeToByteArray()

        val sink = smb.streaming.openSink("report.bin")
        try {
            sink.write(content, 0, content.size)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }

        assertContentEquals(content, smb.read("report.bin"))
        assertTrue(
            gateway.operations.contains("openSink report.bin"),
            "a streamed write must use the handle path, not the staged one: ${gateway.operations}",
        )
        assertFalse(
            gateway.operations.any { it.startsWith("write ") },
            "a streamed write must not also go through the whole-file path: ${gateway.operations}",
        )
        assertEquals(emptyList(), gateway.leftovers())
    }

    @Test
    fun aStreamedSourceOfAFolderOrAReparsePointIsRefusedBeforeAHandleExists() = runTest {
        gateway.mkdirs("photos")
        gateway.putReparsePoint("shortcut")

        assertFailsWith<BackendException> { smb.streaming.openSource("photos") }
        assertFailsWith<BackendException> { smb.streaming.openSource("shortcut") }

        assertTrue(
            gateway.operations.none { it.startsWith("openSource") },
            "the refusals have to come before the file is opened: ${gateway.operations}",
        )
    }

    /**
     * The acceptance case for a failed stream: the source dies at 700 KB of 3 MiB.
     *
     * [copyInto] is the engine's own staged copy, so what is asserted here is the engines' promise and not a test-only
     * arrangement: the sink is the staged path, a failure aborts it, and the final path was never written at all.
     */
    @Test
    fun aCopyThatFailsMidStreamLeavesNeitherTheStagedFileNorTheFinalOne() = runTest {
        val source = FakeBackend()
        source.write("big.bin", ByteArray(3 * 1024 * 1024) { index -> (index % 251).toByte() })
        source.failAfterBytesServed = 700_000
        val staged = "big.bin$STAGING_SUFFIX"

        assertFailsWith<BackendException> {
            copyInto(source, smb, "big.bin", staged, MessageDigestHasher())
        }

        assertFalse(gateway.exists("big.bin"), "a failed stream wrote the final path")
        assertFalse(gateway.exists(staged), "the aborted sink left the staged file behind")
        assertEquals(emptyList(), gateway.leftovers())
    }

    private companion object {
        fun config(): SmbConfig = SmbConfig(
            host = "fileserver.local",
            rootPath = "/share",
            username = "wattsy",
            password = "not-a-real-password",
        )
    }
}
