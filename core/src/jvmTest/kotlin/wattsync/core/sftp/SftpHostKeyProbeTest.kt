package wattsync.core.sftp

import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The probe a user reaches for when the app asks for a fingerprint.
 *
 * It is checked against the fixture's own independent reading of the same server key: the fixture connects with
 * `StrictHostKeyChecking=no` and reads `session.hostKey.key`, which is a different route to the same bytes. If the
 * probe's capture or hashing were wrong, these two would not agree.
 */
class SftpHostKeyProbeTest {

    @Test
    fun theProbeReportsTheKeyTheServerActuallyPresents() = runBlocking {
        val server = TestSftpServer()
        try {
            assertEquals(server.fingerprint, SftpHostKeyProbe.fetchFingerprint("127.0.0.1", server.port))
        } finally {
            server.close()
        }
    }

    @Test
    fun theResultIsTheNormalisedFormTheConfigAccepts() = runBlocking {
        val server = TestSftpServer()
        try {
            val fingerprint = SftpHostKeyProbe.fetchFingerprint("127.0.0.1", server.port)
            assertEquals(64, fingerprint.length)
            assertTrue(fingerprint.all { it in '0'..'9' || it in 'a'..'f' })
            assertEquals(fingerprint, SftpConfig.normalizeFingerprint(fingerprint))
        } finally {
            server.close()
        }
    }

    @Test
    fun twoReadsOfOneServerAgree() = runBlocking {
        val server = TestSftpServer()
        try {
            val first = SftpHostKeyProbe.fetchFingerprint("127.0.0.1", server.port)
            val second = SftpHostKeyProbe.fetchFingerprint("127.0.0.1", server.port)
            assertEquals(first, second)
        } finally {
            server.close()
        }
    }

    @Test
    fun nothingListeningIsReportedAsNoKeyRatherThanAsAFingerprint() = runBlocking {
        val closedPort = ServerSocket(0).use { it.localPort }
        assertFailsWith<SftpHostKeyUnavailable> {
            SftpHostKeyProbe.fetchFingerprint("127.0.0.1", closedPort, timeoutMillis = 2_000)
        }
        Unit
    }
}
