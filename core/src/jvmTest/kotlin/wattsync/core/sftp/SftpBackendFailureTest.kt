package wattsync.core.sftp

import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException

/**
 * The failures an SFTP session actually produces, injected on the server's side of the protocol.
 *
 * A classifier table can be written without a server, and [SftpFailuresTest] does that. What it cannot
 * show is that the channel a `put` was using really did break, that the previous content really is
 * still there afterwards, and that a wedged server really does release the mutex — so each acceptance
 * criterion of #127 that names a fault has a listener here that produces it.
 */
class SftpBackendFailureTest {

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
    fun droppedChannelDuringUploadIsRetriedAndLeavesOneCompleteFile() = runTest {
        val server = start(DropChannelAfterBytes(64 * 1024))
        val backend = open(server)
        val content = ByteArray(300_000) { (it % 251).toByte() }

        backend.write("photos/report.bin", content)

        assertContentEquals(content, backend.read("photos/report.bin"))
        assertEquals(listOf("photos", "photos/report.bin"), backend.list("").map { it.path })
        assertEquals(2, server.authentications.get(), "the dropped channel should have been reconnected once")
    }

    @Test
    fun failedUploadLeavesThePreviousContentAndNoTemporaryFile() = runTest {
        val refusals = RefuseWrites()
        val server = start(refusals)
        val backend = open(server)
        backend.write("report.txt", "original".encodeToByteArray())

        refusals.armed.set(true)
        assertFailsWith<BackendException> { backend.write("report.txt", ByteArray(200_000)) }

        assertContentEquals("original".encodeToByteArray(), backend.read("report.txt"))
        assertEquals(listOf("report.txt"), backend.list("").map { it.path })
    }

    @Test
    fun lostAcknowledgementOnMoveIsReportedRatherThanRetried() = runTest {
        val rename = DropChannelAfterRename()
        val server = start(rename)
        val backend = open(server)
        backend.write("source.txt", "moved".encodeToByteArray())

        rename.armed.set(true)
        val failure = assertFailsWith<BackendException> { backend.move("source.txt", "target.txt") }

        assertEquals(1, rename.renames.get(), "a lost acknowledgement must be reported, not repeated")
        assertEquals(1, server.authentications.get(), "reporting it must not have reconnected either")
        assertFalse(
            failure is NotFoundException,
            "the rename had happened; reporting it as a missing source would fail a run over a move that worked",
        )
        assertContentEquals("moved".encodeToByteArray(), backend.read("target.txt"))
    }

    @Test
    fun refusedPasswordIsReportedWithoutReconnecting() = runTest {
        val server = start()
        val refused = open(server, password = "wrong")

        assertFailsWith<BackendException> { refused.list("") }
        assertEquals(1, server.authentications.get(), "a rejected password is not worth a second attempt")
    }

    @Test
    fun wedgedServerFailsTheOperationWithoutHoldingTheMutex() = runTest {
        val stall = CountDownLatch(1)
        val server = start(StallWrites(stall))
        val backend = open(server, callTimeoutMillis = 300)
        try {
            val startedAt = System.nanoTime()
            assertFailsWith<BackendException> { backend.write("wedged.bin", ByteArray(200_000)) }
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue(elapsedMillis < 10_000, "the deadline should have ended the call, not the socket: $elapsedMillis ms")

            backend.createDirectory("after")
            assertTrue(backend.list("").any { it.path == "after" && it.isDirectory })
        } finally {
            stall.countDown()
        }
    }

    private fun start(vararg listeners: SftpEventListener): TestSftpServer =
        TestSftpServer(listeners.toList()).also { servers.add(it) }

    private fun open(
        server: TestSftpServer,
        password: String = "secret",
        callTimeoutMillis: Int = 300_000,
    ): SftpBackend = server.backend(
        server.defaultConfig(password = password, callTimeoutMillis = callTimeoutMillis),
    ).also { backends.add(it) }

    private class DropChannelAfterBytes(private val dropAfterBytes: Int) : SftpEventListener {

        private val written = AtomicInteger()
        private val dropped = AtomicBoolean(false)

        override fun writing(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
        ) {
            if (dropped.get()) return
            if (written.addAndGet(dataLen) < dropAfterBytes) return
            if (dropped.compareAndSet(false, true)) session.close(true)
        }
    }

    private class RefuseWrites : SftpEventListener {

        val armed = AtomicBoolean(false)

        override fun writing(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
        ) {
            if (armed.get()) throw java.io.IOException("write refused by the fixture")
        }
    }

    /**
     * Performs the rename the client asked for and then drops the connection before answering it.
     *
     * That is the one fault the protocol cannot be made to produce on its own: a server that applied a
     * `move` and never sent the answer looks, from the client, exactly like a server that dropped the
     * request. The fixture moves the file itself so the test can assert the state the retry would have
     * turned into "not found".
     */
    private class DropChannelAfterRename : SftpEventListener {

        val armed = AtomicBoolean(false)
        val renames = AtomicInteger()

        override fun moving(
            session: ServerSession,
            srcPath: Path,
            dstPath: Path,
            opts: Collection<CopyOption>,
        ) {
            if (!armed.get()) return
            renames.incrementAndGet()
            Files.move(srcPath, dstPath)
            session.close(true)
        }
    }

    private class StallWrites(private val stall: CountDownLatch) : SftpEventListener {

        override fun writing(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
        ) {
            stall.await(30, TimeUnit.SECONDS)
        }
    }
}
