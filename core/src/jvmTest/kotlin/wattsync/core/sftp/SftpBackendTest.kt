package wattsync.core.sftp

import com.jcraft.jsch.JSch
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import wattsync.core.spi.BackendException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SftpBackendTest {
    private lateinit var server: SshServer
    private lateinit var serverDirectory: File
    private lateinit var root: File
    private lateinit var backend: SftpBackend
    private lateinit var fingerprint: String
    private val authAttempts = AtomicInteger()

    @BeforeTest
    fun setup() {
        serverDirectory = Files.createTempDirectory("wattsync-sftp-server").toFile()
        root = Files.createTempDirectory("wattsync-sftp-root").toFile()
        authAttempts.set(0)
        server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = SimpleGeneratorHostKeyProvider(
            File(serverDirectory, "host-key").toPath(),
        )
        server.passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
            authAttempts.incrementAndGet()
            username == "user" && password == "secret"
        }
        server.subsystemFactories = listOf(SftpSubsystemFactory())
        server.start()
        fingerprint = fetchHostKeyFingerprint()
        authAttempts.set(0)
        backend = backend(rootPath = root.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { backend.close() }
        server.stop(true)
        root.deleteRecursively()
        serverDirectory.deleteRecursively()
    }

    @Test
    fun writeReadListMetadataRoundtrip() = runTest {
        backend.write("sub/hello.txt", "world".encodeToByteArray())

        assertContentEquals("world".encodeToByteArray(), backend.read("sub/hello.txt"))
        val entries = backend.list("")
        val file = entries.first { it.path == "sub/hello.txt" }
        assertFalse(file.isDirectory)
        assertEquals(5L, file.sizeBytes)
        assertTrue(file.modifiedAtEpochMillis != null)
        assertTrue(entries.any { it.path == "sub" && it.isDirectory })
        assertEquals(5L, backend.metadata("sub/hello.txt").sizeBytes)
    }

    @Test
    fun handlesSpacesAndUnicodeNames() = runTest {
        backend.write("my dir/Äpfel & Co.txt", "content".encodeToByteArray())

        assertTrue(backend.list("").any { it.path == "my dir/Äpfel & Co.txt" })
        assertContentEquals(
            "content".encodeToByteArray(),
            backend.read("my dir/Äpfel & Co.txt"),
        )
    }

    @Test
    fun moveOverwritesExistingFile() = runTest {
        backend.write("a.txt", "one".encodeToByteArray())
        backend.write("b.txt", "two".encodeToByteArray())

        backend.move("a.txt", "b.txt")

        assertContentEquals("one".encodeToByteArray(), backend.read("b.txt"))
        assertFailsWith<BackendException> { backend.read("a.txt") }
    }

    @Test
    fun recursiveDeleteAndMissingDelete() = runTest {
        backend.write("a/b/c.txt", byteArrayOf(1))
        backend.delete("a", recursive = true)
        assertTrue(backend.list("").isEmpty())
        backend.delete("missing.txt", recursive = false)
    }

    @Test
    fun nonRecursiveDeleteRefusesNonEmptyDirectory() = runTest {
        backend.write("a/b.txt", byteArrayOf(1))

        assertFailsWith<BackendException> { backend.delete("a", recursive = false) }
        assertContentEquals(byteArrayOf(1), backend.read("a/b.txt"))
    }

    @Test
    fun createDirectoryIsIdempotent() = runTest {
        backend.createDirectory("x/y")
        backend.createDirectory("x/y")

        assertTrue(backend.list("").any { it.path == "x/y" && it.isDirectory })
    }

    @Test
    fun wrongHostKeyIsRejectedBeforeAuthentication() = runTest {
        val untrusted = backend(
            rootPath = root.absolutePath,
            fingerprint = "00".repeat(32),
        )
        try {
            assertFailsWith<BackendException> { untrusted.list("") }
            assertEquals(0, authAttempts.get())
        } finally {
            untrusted.close()
        }
    }

    @Test
    fun wrongPasswordIsRejected() = runTest {
        val unauthenticated = SftpBackend(
            SftpConfig(
                host = "127.0.0.1",
                port = server.port,
                username = "user",
                password = "wrong",
                hostKeyFingerprint = fingerprint,
                rootPath = root.absolutePath,
            ),
        )
        try {
            assertFailsWith<BackendException> { unauthenticated.list("") }
        } finally {
            unauthenticated.close()
        }
    }

    @Test
    fun privateKeyAuthenticationWorks() = runTest {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val keyPair = generator.generateKeyPair()
        server.publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
            authAttempts.incrementAndGet()
            username == "keyuser" && key == keyPair.public
        }
        val encoded = Base64.getMimeEncoder(64, "\n".encodeToByteArray())
            .encodeToString(keyPair.private.encoded)
        val privateKeyPem = "-----BEGIN PRIVATE KEY-----\n$encoded\n-----END PRIVATE KEY-----\n"
        val keyBackend = SftpBackend(
            SftpConfig(
                host = "127.0.0.1",
                port = server.port,
                username = "keyuser",
                privateKeyPem = privateKeyPem,
                hostKeyFingerprint = fingerprint,
                rootPath = root.absolutePath,
            ),
        )
        try {
            keyBackend.write("key.txt", " authenticated".encodeToByteArray())
            assertContentEquals(" authenticated".encodeToByteArray(), keyBackend.read("key.txt"))
        } finally {
            keyBackend.close()
        }
    }

    @Test
    fun symlinksAreNotFollowed() = runTest {
        val outside = Files.createTempFile("wattsync-sftp-outside", ".txt").toFile()
        try {
            outside.writeText("outside")
            Files.createSymbolicLink(
                File(root, "link.txt").toPath(),
                outside.toPath(),
            )

            assertTrue(backend.list("").none { it.path == "link.txt" })
            assertFailsWith<BackendException> { backend.metadata("link.txt") }
            assertFailsWith<BackendException> { backend.read("link.txt") }
        } finally {
            outside.delete()
        }
    }

    @Test
    fun pathTraversalIsRejected() = runTest {
        assertFailsWith<IllegalArgumentException> { backend.read("../outside.txt") }
        assertFailsWith<BackendException> { backend.delete("", recursive = true) }
    }

    @Test
    fun duplicateCopiesThroughASecondConnection() = runTest {
        val content = ByteArray(200_000) { (it % 256).toByte() }
        backend.write("source.bin", content)

        val result = backend.duplicate("source.bin", "copy.bin", wattsync.core.hash.MessageDigestHasher())

        assertEquals(content.size.toLong(), result.bytesCopied)
        assertEquals(
            wattsync.core.hash.MessageDigestHasher().sha256Hex(content),
            result.sha256Hex,
        )
        assertContentEquals(content, backend.read("copy.bin"))
        assertContentEquals(content, backend.read("source.bin"))
    }

    @Test
    fun aSecondConcurrentTransferIsRefusedWithAnActionableMessage() = runTest {
        backend.write("held.txt", "content".encodeToByteArray())

        val first = backend.openInputStream("held.txt")
        val failure = assertFailsWith<BackendException> { backend.openOutputStream("other.txt", null) }
        first.close()

        assertTrue(failure.message!!.contains("one transfer at a time"))

        val second = backend.openInputStream("held.txt")
        first.close()
        second.close()
        backend.write("after.txt", "still works".encodeToByteArray())
        assertContentEquals("still works".encodeToByteArray(), backend.read("after.txt"))
    }

    private fun backend(rootPath: String, fingerprint: String = this.fingerprint) = SftpBackend(
        SftpConfig(
            host = "127.0.0.1",
            port = server.port,
            username = "user",
            password = "secret",
            hostKeyFingerprint = fingerprint,
            rootPath = rootPath,
        ),
    )

    private fun fetchHostKeyFingerprint(): String {
        val jsch = JSch()
        val session = jsch.getSession("user", "127.0.0.1", server.port)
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
