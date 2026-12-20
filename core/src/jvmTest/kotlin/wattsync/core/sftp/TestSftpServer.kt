package wattsync.core.sftp

import com.jcraft.jsch.JSch
import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory

/**
 * An in-process SFTP server rooted at a temporary directory, for tests that need a real session.
 *
 * It exists so the conformance suite does not have to copy the fixture out of [SftpBackendTest]: a
 * second copy of a server setup is a second place to get the host-key pinning wrong.
 */
internal class TestSftpServer {

    private val stateDirectory: File = Files.createTempDirectory("wattsync-sftp-server").toFile()

    /** The directory the session is rooted at, on this machine's file system. */
    val root: File = Files.createTempDirectory("wattsync-sftp-root").toFile()

    private val server: SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        port = 0
        keyPairProvider = SimpleGeneratorHostKeyProvider(File(stateDirectory, "host-key").toPath())
        passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
            username == "user" && password == "secret"
        }
        subsystemFactories = listOf(SftpSubsystemFactory())
        start()
    }

    val port: Int get() = server.port

    val fingerprint: String by lazy { fetchHostKeyFingerprint() }

    fun backend(rootPath: String = root.absolutePath): SftpBackend = SftpBackend(
        SftpConfig(
            host = "127.0.0.1",
            port = port,
            username = "user",
            password = "secret",
            hostKeyFingerprint = fingerprint,
            rootPath = rootPath,
        ),
    )

    fun close() {
        server.stop(true)
        root.deleteRecursively()
        stateDirectory.deleteRecursively()
    }

    private fun fetchHostKeyFingerprint(): String {
        val jsch = JSch()
        val session = jsch.getSession("user", "127.0.0.1", port)
        session.setConfig("StrictHostKeyChecking", "no")
        session.setPassword("secret")
        session.connect()
        try {
            val wireKey = Base64.getDecoder().decode(session.hostKey.key)
            return SftpConfig.fingerprintSha256(wireKey)
        } finally {
            session.disconnect()
        }
    }
}
