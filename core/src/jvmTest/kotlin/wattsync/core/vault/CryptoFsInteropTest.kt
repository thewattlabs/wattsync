package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import org.cryptomator.cryptofs.CryptoFileSystemProperties
import org.cryptomator.cryptofs.CryptoFileSystemProvider
import org.cryptomator.cryptolib.api.Masterkey
import org.cryptomator.cryptolib.api.MasterkeyLoader
import org.cryptomator.cryptolib.common.MasterkeyFileAccess
import wattsync.core.local.NioLocalBackend
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CryptoFsInteropTest {

    private val passphrase = "interop-test-passphrase"
    private val crypto = JniVaultCrypto()

    private fun newVaultDir(): File = Files.createTempDirectory("wattsync-interop").toFile()

    private fun cryptoFsProperties(vaultDir: File): CryptoFileSystemProperties {
        val masterkeyFile = vaultDir.toPath().resolve(Vault.MASTERKEY_FILE_NAME)
        val access = MasterkeyFileAccess(ByteArray(0), SecureRandom())
        val keyLoader = MasterkeyLoader { access.load(masterkeyFile, passphrase) }
        return CryptoFileSystemProperties.cryptoFileSystemProperties()
            .withKeyLoader(keyLoader)
            .build()
    }

    private fun createCryptoFsVault(vaultDir: File) {
        val rawKey = ByteArray(64).also { SecureRandom().nextBytes(it) }
        val access = MasterkeyFileAccess(ByteArray(0), SecureRandom())
        access.persist(Masterkey(rawKey), vaultDir.toPath().resolve(Vault.MASTERKEY_FILE_NAME), passphrase)
        CryptoFileSystemProvider.initialize(
            vaultDir.toPath(),
            cryptoFsProperties(vaultDir),
            URI.create("masterkeyfile:masterkey.cryptomator"),
        )
    }

    @Test
    fun cryptoFsCreatedVaultIsReadableByUs() = runTest {
        val vaultDir = newVaultDir()
        try {
            createCryptoFsVault(vaultDir)
            val fs = CryptoFileSystemProvider.newFileSystem(vaultDir.toPath(), cryptoFsProperties(vaultDir))
            try {
                Files.write(fs.getPath("/hello.txt"), "hello cryptofs".encodeToByteArray())
                Files.createDirectories(fs.getPath("/docs"))
                Files.write(fs.getPath("/docs/report.pdf"), ByteArray(100_000) { (it % 251).toByte() })
                Files.write(fs.getPath("/empty.txt"), ByteArray(0))
            } finally {
                fs.close()
            }

            val backend = NioLocalBackend(vaultDir)
            val vault = VaultManager.unlock(backend, crypto, passphrase)
            val vaultBackend = VaultBackend(backend, vault)

            assertEquals("hello cryptofs", vaultBackend.read("hello.txt").decodeToString())
            assertEquals(0, vaultBackend.read("empty.txt").size)
            val report = vaultBackend.read("docs/report.pdf")
            assertEquals(100_000, report.size)
            assertEquals(0, report[0])
            assertEquals(99_999 % 251, report[99_999].toInt() and 0xff)

            val entries = vaultBackend.list("").map { it.path }.toSet()
            assertEquals(setOf("hello.txt", "empty.txt", "docs", "docs/report.pdf"), entries)

            val meta = vaultBackend.metadata("docs/report.pdf")
            assertEquals(100_000, meta.sizeBytes)
            assertFalse(meta.isDirectory)
            assertTrue(vaultBackend.metadata("docs").isDirectory)
        } finally {
            vaultDir.deleteRecursively()
        }
    }

    @Test
    fun ourVaultIsReadableByCryptoFs() = runTest {
        val vaultDir = newVaultDir()
        try {
            val backend = NioLocalBackend(vaultDir)
            val vault = VaultManager.create(backend, crypto, passphrase)
            val vaultBackend = VaultBackend(backend, vault)

            vaultBackend.write("hello.txt", "hello wattsync".encodeToByteArray())
            vaultBackend.write("docs/report.pdf", ByteArray(100_000) { (it % 251).toByte() })
            vaultBackend.write("empty.txt", ByteArray(0))
            val longName = "a".repeat(200) + ".txt"
            vaultBackend.write(longName, "long name content".encodeToByteArray())

            val fs = CryptoFileSystemProvider.newFileSystem(vaultDir.toPath(), cryptoFsProperties(vaultDir))
            try {
                assertEquals("hello wattsync", Files.readAllBytes(fs.getPath("/hello.txt")).decodeToString())
                assertEquals(0, Files.readAllBytes(fs.getPath("/empty.txt")).size)
                val report = Files.readAllBytes(fs.getPath("/docs/report.pdf"))
                assertEquals(100_000, report.size)
                assertEquals(0, report[0])
                assertEquals("long name content", Files.readAllBytes(fs.getPath("/$longName")).decodeToString())

                val names = Files.list(fs.getPath("/")).use { stream ->
                    stream.map { it.fileName.toString() }.toList()
                }
                assertTrue(names.contains("hello.txt"))
                assertTrue(names.contains("docs"))
                assertTrue(names.contains("empty.txt"))
                assertTrue(names.contains(longName))
            } finally {
                fs.close()
            }
        } finally {
            vaultDir.deleteRecursively()
        }
    }

    /**
     * A file written through the streamed path, in several chunks, is a file `cryptofs` reads.
     *
     * The chunk boundary is the format's own 32 KiB, so 200 000 bytes is six chunks and 8 192 left over: a streamed write
     * that got the header, the chunk indices or the trailing partial chunk wrong would be visible here rather than only
     * in a round trip through our own decryptor.
     */
    @Test
    fun aStreamedMultiChunkFileIsReadableByCryptoFs() = runTest {
        val vaultDir = newVaultDir()
        try {
            val backend = NioLocalBackend(vaultDir)
            val vault = VaultManager.create(backend, crypto, passphrase)
            val vaultBackend = VaultBackend(backend, vault)
            val content = ByteArray(200_000) { (it % 251).toByte() }

            val sink = vaultBackend.streaming!!.openSink("docs/streamed.bin")
            try {
                var offset = 0
                while (offset < content.size) {
                    val length = minOf(40_960, content.size - offset)
                    sink.write(content, offset, length)
                    offset += length
                }
            } finally {
                sink.close()
            }

            val fs = CryptoFileSystemProvider.newFileSystem(vaultDir.toPath(), cryptoFsProperties(vaultDir))
            try {
                val read = Files.readAllBytes(fs.getPath("/docs/streamed.bin"))
                assertEquals(content.size, read.size)
                assertTrue(read.contentEquals(content), "cryptofs reads what the streamed write sealed")
            } finally {
                fs.close()
            }
        } finally {
            vaultDir.deleteRecursively()
        }
    }

    /** And the other direction: a multi-chunk file `cryptofs` wrote, read a chunk at a time. */
    @Test
    fun aCryptoFsMultiChunkFileIsReadableThroughTheStreamedPath() = runTest {
        val vaultDir = newVaultDir()
        try {
            createCryptoFsVault(vaultDir)
            val content = ByteArray(150_003) { (it % 241).toByte() }
            val fs = CryptoFileSystemProvider.newFileSystem(vaultDir.toPath(), cryptoFsProperties(vaultDir))
            try {
                Files.write(fs.getPath("/report.bin"), content)
            } finally {
                fs.close()
            }

            val backend = NioLocalBackend(vaultDir)
            val vault = VaultManager.unlock(backend, crypto, passphrase)
            val vaultBackend = VaultBackend(backend, vault)

            val source = vaultBackend.streaming!!.openSource("report.bin")
            val out = java.io.ByteArrayOutputStream()
            try {
                val buffer = ByteArray(7_919)
                while (true) {
                    val read = source.read(buffer, 0, buffer.size)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
            } finally {
                source.close()
            }

            assertTrue(out.toByteArray().contentEquals(content), "the streamed read is byte for byte what cryptofs wrote")
        } finally {
            vaultDir.deleteRecursively()
        }
    }

    @Test
    fun wrongPassphraseIsRejectedByBoth() = runTest {
        val vaultDir = newVaultDir()
        try {
            val backend = NioLocalBackend(vaultDir)
            VaultManager.create(backend, crypto, passphrase)
            var failed = false
            try {
                VaultManager.unlock(backend, crypto, "wrong-passphrase")
            } catch (e: Exception) {
                failed = true
            }
            assertTrue(failed, "unlock with wrong passphrase should fail")

            val props = CryptoFileSystemProperties.cryptoFileSystemProperties()
                .withKeyLoader(MasterkeyLoader {
                    MasterkeyFileAccess(ByteArray(0), SecureRandom())
                        .load(vaultDir.toPath().resolve(Vault.MASTERKEY_FILE_NAME), "wrong-passphrase")
                })
                .build()
            var cryptoFsFailed = false
            try {
                CryptoFileSystemProvider.newFileSystem(vaultDir.toPath(), props)
            } catch (e: Exception) {
                cryptoFsFailed = true
            }
            assertTrue(cryptoFsFailed, "cryptofs should reject wrong passphrase")
        } finally {
            vaultDir.deleteRecursively()
        }
    }
}
