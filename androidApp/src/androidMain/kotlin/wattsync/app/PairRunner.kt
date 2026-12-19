package wattsync.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.Closeable
import java.io.File
import kotlin.time.Clock
import wattsync.core.filen.FilenBackend
import wattsync.core.filen.JniFilenCrypto
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.FileTransferLogStore
import wattsync.core.local.SafLocalBackend
import wattsync.core.model.BackendType
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.secrets.AndroidKeystoreSecretStore
import wattsync.core.sftp.SftpBackend
import wattsync.core.sftp.SftpConfig
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.SubfolderBackend
import wattsync.core.state.FileSyncStateStore
import wattsync.core.sync.BackupEngine
import wattsync.core.sync.PairRunLock
import wattsync.core.sync.TwoWaySyncEngine
import wattsync.core.vault.JniVaultCrypto
import wattsync.core.vault.Vault
import wattsync.core.vault.VaultBackend
import wattsync.core.vault.VaultManager
import wattsync.core.webdav.WebDavBackend

class MissingCredentialException(message: String) : BackendException(message)

class PairRunner(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val client = HttpClient(OkHttp) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = 120_000
            requestTimeoutMillis = 30 * 60_000
        }
    }
    private val logStore = FileTransferLogStore(File(appContext.filesDir, "transfer-log.jsonl"))
    private val stateStore = FileSyncStateStore(File(appContext.filesDir, "sync-state.json"))
    private val runLock = PairRunLock(File(appContext.filesDir, "locks"))
    private val secretStore = AndroidKeystoreSecretStore(appContext)
    private val vaultCrypto = JniVaultCrypto()
    private val filenCrypto = JniFilenCrypto()
    private val hasher = MessageDigestHasher()
    private val browsingSftp = mutableListOf<SftpBackend>()

    suspend fun run(pair: StoredPair, credentials: RunCredentials = RunCredentials()): String =
        runLock.withPairLock(pair.id) { runLocked(pair, credentials) }

    private suspend fun runLocked(pair: StoredPair, credentials: RunCredentials): String {
        val openSftp = mutableListOf<SftpBackend>()
        try {
            val sourceConfig = pair.sourceConfig()
            val targetConfig = pair.targetConfig()
            var source = createBackend(
                pair.id,
                sourceConfig,
                SOURCE_SIDE,
                SideCredentials(
                    credentials.sourcePassword,
                    credentials.sourcePrivateKey,
                    credentials.sourcePrivateKeyPassphrase,
                    credentials.sourceTwoFactorCode,
                ),
                openSftp,
            )
            var target = createBackend(
                pair.id,
                targetConfig,
                TARGET_SIDE,
                SideCredentials(
                    credentials.targetPassword,
                    credentials.targetPrivateKey,
                    credentials.targetPrivateKeyPassphrase,
                    credentials.targetTwoFactorCode,
                ),
                openSftp,
            )

            if (pair.sourceVault) {
                val passphrase = secretStore.get(vaultSecretKey(pair.id, SOURCE_SIDE))
                source = VaultBackend(source, resolveVault(source, pair, passphrase))
            }
            if (pair.targetVault) {
                val passphrase = secretStore.get(vaultSecretKey(pair.id, TARGET_SIDE))
                target = VaultBackend(target, resolveVault(target, pair, passphrase))
            }

            val syncPair = SyncPair(
                id = pair.id,
                name = pair.name,
                source = endpointRef(pair, sourceConfig, SOURCE_SIDE, pair.sourceVault),
                target = endpointRef(pair, targetConfig, TARGET_SIDE, pair.targetVault),
                mode = pair.mode,
                conflictPolicy = pair.conflictPolicy,
                deletionPolicy = pair.deletionPolicy,
                passphraseHandling = PassphraseHandling.CACHED_IN_SECRET_STORE,
                schedule = pair.schedule,
                allowMassDeletion = pair.allowMassDeletion,
                exclusions = pair.exclusions,
                createdAt = Clock.System.now(),
            )
            return when (pair.mode) {
                SyncMode.BACKUP -> BackupEngine(hasher, logStore).run(syncPair, source, target).describe()
                SyncMode.TWO_WAY -> TwoWaySyncEngine(hasher, logStore, stateStore).run(syncPair, source, target).describe()
            }
        } finally {
            openSftp.forEach { runCatching { it.close() } }
        }
    }

    suspend fun openBackend(
        endpoint: StoredEndpoint,
        side: String,
        credentials: RunCredentials,
    ): Backend = createBackend(
        BROWSE_PAIR_ID,
        endpoint,
        side,
        SideCredentials(
            if (side == SOURCE_SIDE) credentials.sourcePassword else credentials.targetPassword,
            if (side == SOURCE_SIDE) credentials.sourcePrivateKey else credentials.targetPrivateKey,
            if (side == SOURCE_SIDE) {
                credentials.sourcePrivateKeyPassphrase
            } else {
                credentials.targetPrivateKeyPassphrase
            },
            if (side == SOURCE_SIDE) credentials.sourceTwoFactorCode else credentials.targetTwoFactorCode,
        ),
        browsingSftp,
    )

    override fun close() {
        browsingSftp.forEach { backend -> runCatching { backend.closeNow() } }
        browsingSftp.clear()
        client.close()
    }

    private suspend fun createBackend(
        pairId: String,
        endpoint: StoredEndpoint,
        side: String,
        credentials: SideCredentials,
        openSftp: MutableList<SftpBackend>,
    ): Backend {
        val backend: Backend = when (endpoint.type) {
            BackendType.LOCAL -> {
                val root = DocumentFile.fromTreeUri(appContext, Uri.parse(endpoint.location))
                    ?: throw IllegalStateException("Invalid $side local folder")
                SafLocalBackend(appContext, root)
            }
            BackendType.WEBDAV -> {
                val password = credentials.password
                    ?: secretStore.get(credentialSecretKey(pairId, side, CredentialKind.PASSWORD))
                    ?: if (side == TARGET_SIDE) secretStore.get(secretKey(pairId)) else null
                WebDavBackend(client, endpoint.location, endpoint.username, password)
            }
            BackendType.FILEN_IO -> {
                val username = endpoint.username?.takeIf { it.isNotBlank() }
                    ?: throw MissingCredentialException("Filen email is missing for the $side side")
                val password = credentials.password
                    ?: secretStore.get(credentialSecretKey(pairId, side, CredentialKind.PASSWORD))
                    ?: throw MissingCredentialException(
                        "Filen password is missing for the $side side; enter it and save it in Keystore",
                    )
                FilenBackend.connect(
                    client,
                    filenCrypto,
                    username,
                    password,
                    twoFactorCode = credentials.twoFactorCode ?: "XXXXXX",
                    rootPath = endpoint.rootPath,
                )
            }
            BackendType.SFTP -> {
                val username = endpoint.username?.takeIf { it.isNotBlank() }
                    ?: throw MissingCredentialException("SFTP username is missing for the $side side")
                val fingerprint = endpoint.hostKeyFingerprint
                    ?: throw MissingCredentialException("SFTP host key fingerprint is missing for the $side side")
                val config = when (endpoint.authMode) {
                    SftpAuthMode.PASSWORD -> SftpConfig(
                        host = endpoint.location,
                        port = endpoint.port,
                        username = username,
                        password = credentials.password
                            ?: secretStore.get(credentialSecretKey(pairId, side, CredentialKind.PASSWORD))
                            ?: throw MissingCredentialException(
                                "SFTP password is missing for the $side side; enter it and save it in Keystore",
                            ),
                        hostKeyFingerprint = fingerprint,
                        rootPath = endpoint.rootPath.ifBlank { "/" },
                    )
                    SftpAuthMode.PRIVATE_KEY -> SftpConfig(
                        host = endpoint.location,
                        port = endpoint.port,
                        username = username,
                        privateKeyPem = credentials.privateKey
                            ?: secretStore.get(credentialSecretKey(pairId, side, CredentialKind.PRIVATE_KEY))
                            ?: throw MissingCredentialException(
                                "SFTP private key is missing for the $side side; enter it and save it in Keystore",
                            ),
                        privateKeyPassphrase = credentials.privateKeyPassphrase
                            ?: secretStore.get(
                                credentialSecretKey(pairId, side, CredentialKind.PRIVATE_KEY_PASSPHRASE),
                            ),
                        hostKeyFingerprint = fingerprint,
                        rootPath = endpoint.rootPath.ifBlank { "/" },
                    )
                }
                SftpBackend(config).also { openSftp.add(it) }
            }
        }
        val subfolder = endpoint.rootPath.trim().trim('/')
        return if (subfolder.isNotEmpty() &&
            endpoint.type != BackendType.SFTP &&
            endpoint.type != BackendType.FILEN_IO
        ) {
            SubfolderBackend(backend, subfolder)
        } else {
            backend
        }
    }

    private fun endpointRef(
        pair: StoredPair,
        endpoint: StoredEndpoint,
        side: String,
        vault: Boolean,
    ) = EndpointRef(
        endpoint.type,
        endpoint.type.name.lowercase(),
        endpoint.rootPath.ifBlank { endpoint.location },
        if (vault) SideEncryption.CRYPTOMATOR_VAULT else SideEncryption.PLAIN,
        if (vault) "${pair.id}:$side" else null,
    )

    private suspend fun resolveVault(backend: Backend, pair: StoredPair, passphrase: String?): Vault =
        VaultManager.resolve(
            backend,
            vaultCrypto,
            passphrase,
            createIfMissing = pair.vaultMode == VaultMode.CREATE_NEW,
        )

    private class SideCredentials(
        val password: String?,
        val privateKey: String?,
        val privateKeyPassphrase: String?,
        val twoFactorCode: String?,
    )

    companion object {
        const val SOURCE_SIDE = "source"
        const val TARGET_SIDE = "target"
        private const val BROWSE_PAIR_ID = "browse"
    }
}
