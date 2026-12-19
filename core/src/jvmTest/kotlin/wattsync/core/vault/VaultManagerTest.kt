package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import wattsync.core.local.NioLocalBackend
import wattsync.core.spi.BackendException
import wattsync.core.spi.exists
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VaultManagerTest {

    private lateinit var root: File
    private lateinit var backend: NioLocalBackend
    private val crypto = JniVaultCrypto()

    @BeforeTest
    fun setup() {
        root = Files.createTempDirectory("wattsync-vault-manager").toFile()
        backend = NioLocalBackend(root)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun resolveWithoutVaultAndWithoutCreateFails() = runTest {
        assertFailsWith<BackendException> {
            VaultManager.resolve(backend, crypto, "pw", createIfMissing = false)
        }
    }

    @Test
    fun resolveCreatesVaultWhenMissing() = runTest {
        val vault = VaultManager.resolve(backend, crypto, "pw", createIfMissing = true)
        assertTrue(backend.exists(Vault.MASTERKEY_FILE_NAME))
        assertTrue(backend.exists(Vault.VAULT_CONFIG_FILE_NAME))
        val backend2 = VaultBackend(backend, vault)
        backend2.write("a.txt", "content".encodeToByteArray())
        assertContentEquals("content".encodeToByteArray(), backend2.read("a.txt"))
    }

    @Test
    fun resolveUnlocksExistingVault() = runTest {
        val created = VaultManager.resolve(backend, crypto, "pw", createIfMissing = true)
        val backend2 = VaultBackend(backend, created)
        backend2.write("a.txt", "content".encodeToByteArray())

        val resolved = VaultManager.resolve(backend, crypto, "pw", createIfMissing = false)
        val reopened = VaultBackend(backend, resolved)
        assertContentEquals("content".encodeToByteArray(), reopened.read("a.txt"))
    }

    @Test
    fun resolveExistingVaultWithWrongPassphraseFails() = runTest {
        VaultManager.resolve(backend, crypto, "right", createIfMissing = true)
        assertFailsWith<Exception> {
            VaultManager.resolve(backend, crypto, "wrong", createIfMissing = false)
        }
    }

    @Test
    fun resolveWithoutPassphraseFails() = runTest {
        assertFailsWith<BackendException> {
            VaultManager.resolve(backend, crypto, null, createIfMissing = true)
        }
        VaultManager.resolve(backend, crypto, "pw", createIfMissing = true)
        assertFailsWith<BackendException> {
            VaultManager.resolve(backend, crypto, null, createIfMissing = false)
        }
    }
}
