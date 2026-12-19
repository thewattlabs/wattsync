package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.local.NioLocalBackend
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.sync.BackupEngine
import wattsync.core.spi.exists
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EncryptedBackupTest {

    private val crypto = JniVaultCrypto()
    private val passphrase = "backup-test-passphrase"

    private fun pair() = SyncPair(
        id = "encrypted-backup",
        name = "encrypted backup",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.LOCAL, "vault", "", SideEncryption.CRYPTOMATOR_VAULT, vaultId = "v1"),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    @Test
    fun plainToEncryptedBackupIsIncremental() = runTest {
        val sourceDir = Files.createTempDirectory("wattsync-enc-src").toFile()
        val targetDir = Files.createTempDirectory("wattsync-enc-dst").toFile()
        try {
            val source = NioLocalBackend(sourceDir)
            val targetRoot = NioLocalBackend(targetDir)
            val vault = VaultManager.create(targetRoot, crypto, passphrase)
            val target = VaultBackend(targetRoot, vault)
            val logStore = InMemoryTransferLogStore()
            val engine = BackupEngine(MessageDigestHasher(), logStore)

            File(sourceDir, "hello.txt").writeText("hello encrypted world")
            File(sourceDir, "sub").mkdirs()
            File(sourceDir, "sub/data.bin").writeBytes(ByteArray(50_000) { (it % 251).toByte() })

            val run1 = engine.run(pair(), source, target)
            assertEquals(2, run1.uploadedFiles)
            assertContentEquals("hello encrypted world".encodeToByteArray(), target.read("hello.txt"))
            assertEquals(50_000, target.read("sub/data.bin").size)

            val run2 = engine.run(pair(), source, target)
            assertEquals(0, run2.uploadedFiles)
            assertEquals(2, run2.skippedFiles)

            File(sourceDir, "hello.txt").writeText("changed")
            val run3 = engine.run(pair(), source, target)
            assertEquals(1, run3.uploadedFiles)
            assertEquals(1, run3.skippedFiles)
            assertContentEquals("changed".encodeToByteArray(), target.read("hello.txt"))

            val rawNames = targetRoot.list("").map { it.path }
            assertTrue(rawNames.none { it.contains("hello.txt") })
            assertTrue(targetRoot.exists(Vault.MASTERKEY_FILE_NAME))

            val reopenedVault = VaultManager.unlock(targetRoot, crypto, passphrase)
            val reopened = VaultBackend(targetRoot, reopenedVault)
            assertContentEquals("changed".encodeToByteArray(), reopened.read("hello.txt"))
        } finally {
            sourceDir.deleteRecursively()
            targetDir.deleteRecursively()
        }
    }
}
