package wattsync.core.sftp

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import wattsync.core.net.isRetryable
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ValidationException

/**
 * The classification table of #127, one row per case.
 *
 * The rows are written as what a server sends or a socket does, not as what the classifier returns: the
 * point of the table is that each of these is a real answer to a real request, and that the retry either
 * repeats it or does not, on purpose.
 */
class SftpFailuresTest {

    @Test
    fun retriesTheCodesThatMeanTheConnectionFailed() {
        listOf(
            ChannelSftp.SSH_FX_FAILURE,
            ChannelSftp.SSH_FX_CONNECTION_LOST,
            ChannelSftp.SSH_FX_NO_CONNECTION,
        ).forEach { code -> assertTrue(retryable(sftpException(code)), "SSH_FX code $code") }
    }

    @Test
    fun doesNotRetryAnAnswerAboutTheRequest() {
        listOf(
            ChannelSftp.SSH_FX_NO_SUCH_FILE,
            ChannelSftp.SSH_FX_PERMISSION_DENIED,
            ChannelSftp.SSH_FX_OP_UNSUPPORTED,
            ChannelSftp.SSH_FX_BAD_MESSAGE,
            ChannelSftp.SSH_FX_EOF,
        ).forEach { code -> assertFalse(retryable(sftpException(code)), "SSH_FX code $code") }
    }

    @Test
    fun retriesASocketThatGaveUp() {
        assertTrue(retryable(JSchException("session is down")))
        assertTrue(retryable(JSchException("End of IO Stream Read", SocketTimeoutException("Read timed out"))))
        assertTrue(retryable(SocketTimeoutException("Read timed out")))
        assertTrue(retryable(IOException("Pipe closed")))
    }

    @Test
    fun doesNotRetryThisBackendsOwnRefusals() {
        assertFalse(retryable(BackendException("not a directory: x")))
        assertFalse(retryable(NotFoundException("not found: x")))
        assertFalse(retryable(ValidationException("SFTP host must not be blank")))
        assertFalse(retryable(IllegalArgumentException("../outside.txt")))
    }

    @Test
    fun aConnectionThatWasNeverEstablishedIsRetriedForEveryOperation() {
        val notConnected = SftpNotConnected("connect failed", IOException("Connection refused"))

        assertTrue(SftpFailures.repeatable.classify(notConnected).isRetryable())
        assertTrue(SftpFailures.beforeRequest.classify(notConnected).isRetryable())
    }

    @Test
    fun aRejectedCredentialOrHostKeyIsNotRetried() {
        listOf("Auth fail", "Auth cancel", "HostKey has been changed: 127.0.0.1").forEach { message ->
            val refused = SftpNotConnected("SFTP connection failed: $message", JSchException(message))
            assertFalse(SftpFailures.repeatable.classify(refused).isRetryable(), message)
            assertFalse(SftpFailures.beforeRequest.classify(refused).isRetryable(), message)
        }
    }

    @Test
    fun aLostAcknowledgementIsOnlyRetriedWhereRepeatingIsSafe() {
        listOf(
            JSchException("session is down"),
            sftpException(ChannelSftp.SSH_FX_CONNECTION_LOST),
            SocketTimeoutException("Read timed out"),
        ).forEach { lost ->
            assertTrue(retryable(lost), "a read or a write should be repeated after $lost")
            assertFalse(
                SftpFailures.beforeRequest.classify(lost).isRetryable(),
                "a delete, a move or a mkdir must report $lost instead of guessing",
            )
        }
    }

    private fun retryable(failure: Throwable): Boolean =
        SftpFailures.repeatable.classify(failure).isRetryable()

    private fun sftpException(code: Int): SftpException = SftpException(code, "server said $code")
}
