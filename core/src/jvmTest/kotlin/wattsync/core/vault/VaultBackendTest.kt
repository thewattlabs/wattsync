package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import wattsync.core.local.NioLocalBackend
import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.exists
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultBackendTest {

    private lateinit var root: File
    private lateinit var inner: NioLocalBackend
    private lateinit var vaultBackend: VaultBackend
    private val crypto = JniVaultCrypto()

    @BeforeTest
    fun setup() = runTest {
        root = Files.createTempDirectory("wattsync-vault-test").toFile()
        inner = NioLocalBackend(root)
        val vault = VaultManager.create(inner, crypto, "test-passphrase")
        vaultBackend = VaultBackend(inner, vault)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun writeReadRoundtrip() = runTest {
        vaultBackend.write("hello.txt", "secret content".encodeToByteArray())
        assertContentEquals("secret content".encodeToByteArray(), vaultBackend.read("hello.txt"))
    }

    @Test
    fun nestedDirectoriesRoundtrip() = runTest {
        vaultBackend.write("a/b/c/deep.txt", "deep".encodeToByteArray())
        assertContentEquals("deep".encodeToByteArray(), vaultBackend.read("a/b/c/deep.txt"))
        val paths = vaultBackend.list("").map { it.path }.toSet()
        assertEquals(setOf("a", "a/b", "a/b/c", "a/b/c/deep.txt"), paths)
        assertTrue(vaultBackend.list("").first { it.path == "a" }.isDirectory)
    }

    @Test
    fun ciphertextStructureIsEncrypted() = runTest {
        vaultBackend.write("visible-name.txt", "content".encodeToByteArray())
        val rawEntries = inner.list("")
        assertFalse(rawEntries.any { it.path.contains("visible-name") })
        assertTrue(inner.exists(Vault.MASTERKEY_FILE_NAME))
        assertTrue(inner.exists(Vault.VAULT_CONFIG_FILE_NAME))
        val encryptedFile = rawEntries.first { !it.isDirectory && it.path.endsWith(Vault.FILE_SUFFIX) }
        val rawContent = inner.read(encryptedFile.path)
        assertFalse(rawContent.decodeToString().contains("content"))
        assertTrue(rawEntries.any { it.path.startsWith(Vault.DATA_DIR + "/") })
    }

    @Test
    fun longNamesAreShortened() = runTest {
        val longName = "x".repeat(300) + ".txt"
        vaultBackend.write(longName, "long".encodeToByteArray())
        assertContentEquals("long".encodeToByteArray(), vaultBackend.read(longName))
        val paths = vaultBackend.list("").map { it.path }
        assertTrue(paths.contains(longName))
        val rawNames = inner.list("").map { Paths.name(it.path) }
        assertTrue(rawNames.any { it.endsWith(Vault.DEFLATED_SUFFIX) })
    }

    @Test
    fun metadataReportsPlaintextSize() = runTest {
        val content = ByteArray(50_000) { (it % 251).toByte() }
        vaultBackend.write("sized.bin", content)
        val meta = vaultBackend.metadata("sized.bin")
        assertEquals(50_000, meta.sizeBytes)
        assertFalse(meta.isDirectory)
        assertTrue(vaultBackend.metadata("").isDirectory)
    }

    @Test
    fun deleteRemovesFilesAndDirectories() = runTest {
        vaultBackend.write("dir/file.txt", "content".encodeToByteArray())
        vaultBackend.delete("dir/file.txt", recursive = false)
        assertFalse(vaultBackend.list("").any { it.path == "dir/file.txt" })
        vaultBackend.delete("dir", recursive = true)
        assertFalse(vaultBackend.list("").any { it.path == "dir" })
    }

    @Test
    fun moveRenamesWithinSameDirectory() = runTest {
        vaultBackend.write("old.txt", "content".encodeToByteArray())
        vaultBackend.move("old.txt", "new.txt")
        assertContentEquals("content".encodeToByteArray(), vaultBackend.read("new.txt"))
        assertFailsWith<BackendException> { vaultBackend.read("old.txt") }
    }

    @Test
    fun moveAcrossDirectoriesCopies() = runTest {
        vaultBackend.write("a/file.txt", "content".encodeToByteArray())
        vaultBackend.createDirectory("b")
        vaultBackend.move("a/file.txt", "b/file.txt")
        assertContentEquals("content".encodeToByteArray(), vaultBackend.read("b/file.txt"))
        assertFailsWith<BackendException> { vaultBackend.read("a/file.txt") }
    }

    @Test
    fun unlockWithWrongPassphraseFails() = runTest {
        assertFailsWith<Exception> {
            VaultManager.unlock(inner, crypto, "wrong-passphrase")
        }
    }

    @Test
    fun emptyFileRoundtrip() = runTest {
        vaultBackend.write("empty.txt", ByteArray(0))
        assertEquals(0, vaultBackend.read("empty.txt").size)
        assertEquals(0, vaultBackend.metadata("empty.txt").sizeBytes)
    }

    private fun isContentFile(path: String): Boolean =
        Vault.TYPE_FILES.none { it == Paths.name(path) } &&
            !Paths.name(path).endsWith("cryptomator")

    @Test
    fun streamingRoundTripsAcrossChunkBoundaries() = runTest {
        val sizes = listOf(0, 1, 32767, 32768, 32769, 65536, 100_000)
        for (size in sizes) {
            val content = ByteArray(size) { (it % 251).toByte() }
            val path = "chunked/$size.bin"

            val stream = vaultBackend.openOutputStream(path, size.toLong())
            var offset = 0
            while (offset < content.size) {
                val chunk = minOf(7 * 1024, content.size - offset)
                stream.write(content, offset, chunk)
                offset += chunk
            }
            stream.close()

            assertEquals(size.toLong(), vaultBackend.metadata(path).sizeBytes)
            assertContentEquals(content, vaultBackend.read(path), "read back $size bytes")

            val input = vaultBackend.openInputStream(path)
            val collected = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(5 * 1024)
            try {
                while (true) {
                    val read = input.read(buffer, 0, buffer.size)
                    if (read < 0) break
                    collected.write(buffer, 0, read)
                }
            } finally {
                input.close()
            }
            assertContentEquals(content, collected.toByteArray(), "streamed read of $size bytes")
        }
    }

    @Test
    fun aStreamedWriteStoresOneHeaderAndOneChunkPer32KiB() = runTest {
        val content = ByteArray(Vault.CHUNK_CLEARTEXT_LEN.toInt() * 2 + 5) { 9 }

        val stream = vaultBackend.openOutputStream("sized.bin", content.size.toLong())
        stream.write(content, 0, content.size)
        stream.close()

        val stored = inner.list("")
            .filter { !it.isDirectory && isContentFile(it.path) }
            .mapNotNull { it.sizeBytes }
        val expected = Vault.HEADER_LEN +
            (content.size + Vault.CHUNK_CIPHERTEXT_LEN - Vault.CHUNK_CLEARTEXT_LEN) +
            2 * (Vault.CHUNK_CIPHERTEXT_LEN - Vault.CHUNK_CLEARTEXT_LEN)
        assertTrue(
            stored.any { it == expected },
            "expected a $expected byte ciphertext, found $stored",
        )
    }

    @Test
    fun aTruncatedVaultFileFailsInsteadOfReturningShortContent() = runTest {
        vaultBackend.write("truncated.bin", ByteArray(1000) { 3 })

        val stored = inner.list("")
            .filter { !it.isDirectory && isContentFile(it.path) }
            .maxBy { it.sizeBytes ?: 0 }
        val raw = inner.read(stored.path)
        inner.write(stored.path, raw.copyOf(200))

        assertFailsWith<BackendException> {
            val input = vaultBackend.openInputStream("truncated.bin")
            val buffer = ByteArray(4096)
            while (input.read(buffer, 0, buffer.size) >= 0) Unit
        }
    }
}
