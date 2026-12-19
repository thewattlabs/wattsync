package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import wattsync.core.local.NioLocalBackend
import wattsync.core.spi.BackendException
import wattsync.core.spi.exists
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VaultSafetyTest {

    private val crypto = JniVaultCrypto()

    private fun backend(): NioLocalBackend =
        NioLocalBackend(Files.createTempDirectory("wattsync-vault-safety").toFile())

    @Test
    fun createRefusesToOverwriteAnExistingVault() = runTest {
        val backend = backend()
        VaultManager.create(backend, crypto, "passphrase")
        val masterkeyBefore = backend.read(Vault.MASTERKEY_FILE_NAME)

        val failure = assertFailsWith<BackendException> {
            VaultManager.create(backend, crypto, "another-passphrase")
        }
        assertContains(failure.message!!.lowercase(), "refusing to overwrite")

        assertTrue(backend.read(Vault.MASTERKEY_FILE_NAME).contentEquals(masterkeyBefore))
    }

    @Test
    fun createRefusesWhenOnlyADataDirectoryExists() = runTest {
        val backend = backend()
        val vault = VaultManager.create(backend, crypto, "passphrase")
        backend.delete(Vault.MASTERKEY_FILE_NAME, recursive = false)
        backend.delete(Vault.VAULT_CONFIG_FILE_NAME, recursive = false)
        assertTrue(backend.exists(vault.dirPath("")))

        assertFailsWith<BackendException> { VaultManager.create(backend, crypto, "passphrase") }
    }

    @Test
    fun createdVaultUnlocksWithTheSamePassphrase() = runTest {
        val backend = backend()
        val created = VaultManager.create(backend, crypto, "correct horse")
        VaultBackend(backend, created).write("hello.txt", "hello".encodeToByteArray())

        val unlocked = VaultManager.unlock(backend, crypto, "correct horse")
        assertEquals("hello", VaultBackend(backend, unlocked).read("hello.txt").decodeToString())
    }

    @Test
    fun wrongPassphraseFailsWithAUsefulMessage() = runTest {
        val backend = backend()
        VaultManager.create(backend, crypto, "right")
        val failure = assertFailsWith<BackendException> {
            VaultManager.unlock(backend, crypto, "wrong")
        }
        assertTrue(failure.message!!.isNotBlank())
        assertTrue(failure.message!!.contains("passphrase", ignoreCase = true))
    }

    @Test
    fun resolveReportsAMissingVaultInsteadOfCreatingOne() = runTest {
        val backend = backend()
        assertFailsWith<BackendException> {
            VaultManager.resolve(backend, crypto, "passphrase", createIfMissing = false)
        }
    }

    @Test
    fun deletedDirectoryLeavesNoContentDirectoriesBehind() = runTest {
        val backend = backend()
        val vault = VaultBackend(backend, VaultManager.create(backend, crypto, "passphrase"))
        vault.createDirectory("docs")
        vault.write("docs/report.txt", "secret".encodeToByteArray())
        assertTrue(vault.list("").single { it.path == "docs" }.isDirectory)

        val dataDirsBefore = backend.list(Vault.DATA_DIR).count { it.isDirectory }
        vault.delete("docs", recursive = true)
        val dataDirsAfter = backend.list(Vault.DATA_DIR).count { it.isDirectory }

        assertTrue(vault.list("").isEmpty())
        assertTrue(
            dataDirsAfter < dataDirsBefore,
            "deleting a directory must also remove its content directories ($dataDirsBefore -> $dataDirsAfter)",
        )
    }
}
