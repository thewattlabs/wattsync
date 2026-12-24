package wattsync.core.sftp

import com.jcraft.jsch.JSch
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import wattsync.core.net.RetryPolicy

/**
 * An in-process SFTP server rooted at a temporary directory, for tests that need a real session.
 *
 * It exists so the conformance suite does not have to copy the fixture out of [SftpBackendTest]: a
 * second copy of a server setup is a second place to get the host-key pinning wrong. [listeners] is
 * how the failure tests inject a dropped channel, a refused write and a server that stops answering:
 * they sit on the server's side of the protocol, so the client sees what a real fault looks like.
 */
internal class TestSftpServer(private val listeners: List<SftpEventListener> = emptyList()) {

    private val stateDirectory: File = Files.createTempDirectory("wattsync-sftp-server").toFile()

    /** The directory the session is rooted at, on this machine's file system. */
    val root: File = Files.createTempDirectory("wattsync-sftp-root").toFile()

    /** How many sessions authenticated, which is how many times the backend reconnected. */
    val authentications = AtomicInteger()

    private val server: SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        port = 0
        keyPairProvider = SimpleGeneratorHostKeyProvider(File(stateDirectory, "host-key").toPath())
        passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
            authentications.incrementAndGet()
            username == "user" && password == "secret"
        }
        subsystemFactories = listOf(
            SftpSubsystemFactory().apply { listeners.forEach { addSftpEventListener(it) } },
        )
        start()
    }

    val port: Int get() = server.port

    val fingerprint: String by lazy {
        fetchHostKeyFingerprint().also { authentications.set(0) }
    }

    /** A configuration for this server; tests adjust the credential or a deadline from here. */
    fun defaultConfig(
        rootPath: String = root.absolutePath,
        password: String = "secret",
        callTimeoutMillis: Int = 300_000,
    ): SftpConfig = SftpConfig(
        host = "127.0.0.1",
        port = port,
        username = "user",
        password = password,
        hostKeyFingerprint = fingerprint,
        rootPath = rootPath,
        callTimeoutMillis = callTimeoutMillis,
    )

    /**
     * A backend against this server.
     *
     * The default retry policy waits no time at all: the backoff itself is [RetryPolicy]'s own test
     * subject, and a test about a dropped channel should not spend a second proving it backs off.
     */
    fun backend(
        config: SftpConfig = defaultConfig(),
        retry: RetryPolicy = RetryPolicy(
            attempts = 2,
            initialDelay = 0.milliseconds,
            maxDelay = 0.milliseconds,
        ),
    ): SftpBackend = SftpBackend(config, retry)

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
