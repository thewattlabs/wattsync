package wattsync.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import kotlinx.datetime.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.local.SafLocalBackend
import wattsync.core.log.FileTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.secrets.AndroidKeystoreSecretStore
import wattsync.core.spi.Backend
import wattsync.core.state.FileSyncStateStore
import wattsync.core.sync.BackupEngine
import wattsync.core.sync.TwoWaySyncEngine
import wattsync.core.vault.JniVaultCrypto
import wattsync.core.vault.Vault
import wattsync.core.vault.VaultBackend
import wattsync.core.vault.VaultManager
import wattsync.core.webdav.WebDavBackend

class PairRunner(context: Context) {
    private val appContext = context.applicationContext
    private val client = HttpClient(OkHttp)
    private val logStore = FileTransferLogStore(File(appContext.filesDir, "transfer-log.jsonl"))
    private val stateStore = FileSyncStateStore(File(appContext.filesDir, "sync-state.json"))
    private val secretStore = AndroidKeystoreSecretStore(appContext)
    private val vaultCrypto = JniVaultCrypto()
    private val hasher = MessageDigestHasher()

    suspend fun run(pair: StoredPair, password: String?): String {
        val root = DocumentFile.fromTreeUri(appContext, Uri.parse(pair.sourceTreeUri))
            ?: throw IllegalStateException("Invalid source folder")
        var source: Backend = SafLocalBackend(appContext, root)
        var target: Backend = WebDavBackend(client, pair.targetUrl, pair.username, password)

        if (pair.sourceVault) {
            val passphrase = secretStore.get(vaultSecretKey(pair.id, SOURCE_SIDE))
            val vault = resolveVault(source, pair, passphrase)
            source = VaultBackend(source, vault)
        }
        if (pair.targetVault) {
            val passphrase = secretStore.get(vaultSecretKey(pair.id, TARGET_SIDE))
            val vault = resolveVault(target, pair, passphrase)
            target = VaultBackend(target, vault)
        }

        val syncPair = SyncPair(
            id = pair.id,
            name = pair.name,
            source = EndpointRef(
                BackendType.LOCAL,
                "local",
                "",
                if (pair.sourceVault) SideEncryption.CRYPTOMATOR_VAULT else SideEncryption.PLAIN,
                if (pair.sourceVault) pair.id else null,
            ),
            target = EndpointRef(
                BackendType.WEBDAV,
                "webdav",
                pair.targetUrl,
                if (pair.targetVault) SideEncryption.CRYPTOMATOR_VAULT else SideEncryption.PLAIN,
                if (pair.targetVault) pair.id else null,
            ),
            mode = pair.mode,
            conflictPolicy = pair.conflictPolicy,
            deletionPolicy = pair.deletionPolicy,
            passphraseHandling = PassphraseHandling.CACHED_IN_SECRET_STORE,
            schedule = pair.schedule,
            createdAt = Clock.System.now(),
        )
        return when (pair.mode) {
            SyncMode.BACKUP -> {
                val s = BackupEngine(hasher, logStore).run(syncPair, source, target)
                "Backup: uploaded ${s.uploadedFiles}, skipped ${s.skippedFiles}, " +
                    "deleted ${s.deletedFiles}, versioned ${s.versionedFiles}, failed ${s.failedFiles}"
            }
            SyncMode.TWO_WAY -> {
                val s = TwoWaySyncEngine(hasher, logStore, stateStore).run(syncPair, source, target)
                "Two-way: up ${s.uploadedFiles}, down ${s.downloadedFiles}, " +
                    "deleted ${s.deletedFiles}, conflicts ${s.conflictFiles}, failed ${s.failedFiles}"
            }
        }
    }

    private suspend fun resolveVault(backend: Backend, pair: StoredPair, passphrase: String?): Vault =
        VaultManager.resolve(
            backend,
            vaultCrypto,
            passphrase,
            createIfMissing = pair.vaultMode == VaultMode.CREATE_NEW,
        )

    companion object {
        const val SOURCE_SIDE = "source"
        const val TARGET_SIDE = "target"
    }
}
