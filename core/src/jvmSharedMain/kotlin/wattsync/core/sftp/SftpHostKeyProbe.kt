package wattsync.core.sftp

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Thrown when a probe reached nothing that would present a host key. */
class SftpHostKeyUnavailable(host: String, port: Int, cause: Throwable? = null) :
    Exception("could not read the host key of $host:$port", cause)

/**
 * Reads the host key a server presents, so a fingerprint can be pinned without asking the user to type one.
 *
 * It connects as a throwaway user on purpose: the key exchange happens before authentication, so the key is available
 * whether or not the credentials are right, and no account is touched. What it cannot do is decide whether the key is
 * the right one — a key fetched over the network proves only what the network showed you, which is why the caller has to
 * present it for comparison rather than store it silently.
 */
object SftpHostKeyProbe {

    private const val PROBE_USER = "wattsync-host-key-probe"

    suspend fun fetchFingerprint(host: String, port: Int = 22, timeoutMillis: Int = 20_000): String =
        withContext(Dispatchers.IO) {
            val repository = CapturingHostKeyRepository()
            val jsch = JSch()
            jsch.hostKeyRepository = repository
            var failure: Exception? = null
            val session: Session = jsch.getSession(PROBE_USER, host, port)
            try {
                session.setConfig("StrictHostKeyChecking", "ask")
                session.userInfo = SilentUserInfo
                session.timeout = timeoutMillis
                session.connect(timeoutMillis)
            } catch (e: Exception) {
                failure = e
            } finally {
                runCatching { session.disconnect() }
            }
            val key = repository.captured
                ?: throw SftpHostKeyUnavailable(host, port, failure)
            SftpConfig.fingerprintSha256(key)
        }

    private class CapturingHostKeyRepository : HostKeyRepository {

        @Volatile
        var captured: ByteArray? = null
            private set

        override fun check(host: String, key: ByteArray): Int {
            captured = key
            return HostKeyRepository.OK
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit

        override fun remove(host: String?, type: String?) = Unit

        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit

        override fun getKnownHostsRepositoryID(): String = "wattsync-host-key-probe"

        override fun getHostKey(): Array<HostKey> = emptyArray()

        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    private object SilentUserInfo : UserInfo {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String? = null
        override fun promptPassword(message: String?): Boolean = false
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit
    }
}
