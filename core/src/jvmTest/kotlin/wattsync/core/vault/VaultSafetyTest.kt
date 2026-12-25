package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import wattsync.core.local.NioLocalBackend
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.exists
import wattsync.core.spi.metadataOrNull
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    /**
     * The state a create leaves when it is killed after promoting the masterkey: the vault opens, but
     * the directory its root should be in was never written. The next run finishes the job rather
     * than refusing, because the masterkey — the only part a create cannot regenerate — is intact.
     */
    @Test
    fun aCreateThatStoppedBeforeItsRootDirectoryIsFinishedByTheNextRun() = runTest {
        val backend = backend()
        val created = VaultManager.create(backend, crypto, "passphrase")
        backend.delete(created.dirPath(""), recursive = true)
        assertNull(backend.metadataOrNull(created.dirPath("")))

        val reopened = VaultManager.resolve(backend, crypto, "passphrase", createIfMissing = true, repair = true)

        assertNotNull(backend.metadataOrNull(reopened.dirPath("")))
        assertTrue(VaultBackend(backend, reopened).list("").isEmpty())
    }

    /** The same vault, opened by a browse: it may report the damage, it may not repair it. */
    @Test
    fun resolveLeavesTheRootDirectoryAloneWhenTheCallerMayNotWrite() = runTest {
        val backend = backend()
        val created = VaultManager.create(backend, crypto, "passphrase")
        backend.delete(created.dirPath(""), recursive = true)

        VaultManager.resolve(backend, crypto, "passphrase", createIfMissing = true)

        assertNull(backend.metadataOrNull(created.dirPath("")))
    }

    /**
     * A `vault.cryptomator` with no masterkey cannot be opened by anything: its JWT is signed with a
     * key nobody holds any more. It is what a create leaves when it stops between the two promotes,
     * so the next create replaces it instead of refusing forever.
     */
    @Test
    fun createReplacesAConfigLeftByAnAbortedCreate() = runTest {
        val backend = backend()
        val abandoned = VaultManager.create(backend, crypto, "forgotten")
        backend.delete(Vault.MASTERKEY_FILE_NAME, recursive = false)
        backend.delete(Vault.DATA_DIR, recursive = true)
        assertNotNull(backend.metadataOrNull(Vault.VAULT_CONFIG_FILE_NAME))

        val created = VaultManager.resolve(backend, crypto, "remembered", createIfMissing = true, repair = true)

        assertTrue(VaultBackend(backend, created).list("").isEmpty())
        val reopened = VaultManager.unlock(backend, crypto, "remembered")
        assertEquals(created.dirPath(""), reopened.dirPath(""))
    }

    @Test
    fun createCleansUpStagingLeftoversFromAnAbortedAttempt() = runTest {
        val backend = backend()
        val abandoned = VaultManager.create(backend, crypto, "passphrase")
        backend.delete(Vault.MASTERKEY_FILE_NAME, recursive = false)
        backend.delete(Vault.VAULT_CONFIG_FILE_NAME, recursive = false)
        backend.delete(Vault.DATA_DIR, recursive = true)
        backend.write("masterkey.cryptomator.wattsync-staged", "stale".encodeToByteArray())
        backend.write("vault.cryptomator.wattsync-staged", "stale".encodeToByteArray())

        VaultManager.create(backend, crypto, "passphrase")

        assertNull(backend.metadataOrNull("masterkey.cryptomator.wattsync-staged"))
        assertNull(backend.metadataOrNull("vault.cryptomator.wattsync-staged"))
    }

    /**
     * A create that fails before the masterkey is promoted must leave nothing that stops the next
     * attempt. The root directory is written after it, so a failure there is the worst case: the
     * vault exists, and the next open repairs it.
     */
    @Test
    fun aCreateThatFailsLeavesARecoverableVault() = runTest {
        val backend = FailingContentDirectoryBackend(backend())
        assertFailsWith<BackendException> {
            VaultManager.create(backend, crypto, "passphrase")
        }
        assertNotNull(backend.metadataOrNull(Vault.MASTERKEY_FILE_NAME))

        val reopened = VaultManager.resolve(backend, crypto, "passphrase", createIfMissing = true, repair = true)

        assertTrue(VaultBackend(backend, reopened).list("").isEmpty())
    }

    @Test
    fun closingTheVaultWipesTheKeyAndRefusesFurtherWork() = runTest {
        val backend = backend()
        val vault = VaultManager.create(backend, crypto, "passphrase")

        vault.close()
        vault.close()

        assertFailsWith<IllegalStateException> { vault.dirPath("") }
        assertFailsWith<IllegalStateException> { vault.encryptName("", "hello.txt") }
    }

    private class FailingContentDirectoryBackend(private val inner: NioLocalBackend) : Backend by inner {
        private var failuresLeft = 1

        override suspend fun createDirectory(path: String) {
            if (failuresLeft > 0 && path.startsWith("${Vault.DATA_DIR}/") && path.count { it == '/' } == 2) {
                failuresLeft--
                throw BackendException("injected createDirectory failure")
            }
            inner.createDirectory(path)
        }
    }
}
