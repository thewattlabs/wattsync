package wattsync.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.Closeable
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.filen.FilenBackend
import wattsync.core.filen.JniFilenCrypto
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.DebugLog
import wattsync.core.log.NoOpDebugLog
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus
import wattsync.core.local.SafLocalBackend
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.sftp.SftpBackend
import wattsync.core.sftp.SftpConfig
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.sync.BackupEngine
import wattsync.core.sync.BackupRunSummary
import wattsync.core.sync.PairHistory
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.sync.TwoWayRunSummary
import wattsync.core.sync.TwoWaySyncEngine
import wattsync.core.vault.JniVaultCrypto
import wattsync.core.vault.Vault
import wattsync.core.vault.VaultBackend
import wattsync.core.vault.VaultManager
import wattsync.core.webdav.WebDavBackend

class MissingCredentialException(message: String) : BackendException(message)

class PairRunner(
    private val services: AppServices,
    private val debugLog: DebugLog = NoOpDebugLog,
) : Closeable {

    constructor(context: Context, debugLog: DebugLog = NoOpDebugLog) :
        this(AppServices.of(context), debugLog)

    private val appContext = services.context
    private val clientLazy = lazy {
        HttpClient(OkHttp) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 30_000
                socketTimeoutMillis = 120_000
                requestTimeoutMillis = 30 * 60_000
            }
        }
    }
    private val client by clientLazy
    private val logStore = services.transferLog
    private val runRecordStore = services.runRecords
    private val stateStore = services.syncState
    private val runLock = services.runLock
    private val secretStore = services.secrets
    private val vaultCrypto = JniVaultCrypto()
    private val filenCrypto = JniFilenCrypto()
    private val hasher = MessageDigestHasher()

    suspend fun run(pair: StoredPair, credentials: RunCredentials = RunCredentials()): String =
        runLock.withPairLock(pair.id) { runLocked(pair, credentials) }

    /**
     * Throws [RunAlreadyInProgressException] rather than waiting: a user who asked to clear a
     * history deserves to know a run is using it, not to have the app block for ten minutes.
     */
    suspend fun clearHistory(pairId: String) =
        PairHistory.clear(pairId, runLock, stateStore, logStore)

    private suspend fun runLocked(pair: StoredPair, credentials: RunCredentials): String {
        val startedAt = Clock.System.now()
        debugLog.info("PairRunner", "run started for pair ${pair.id} mode ${pair.mode}")
        val openSftp = mutableListOf<SftpBackend>()
        try {
            val sourceConfig = pair.sourceConfig()
            val targetConfig = pair.targetConfig()
            var source = createBackend(
                pair,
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
                pair,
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
                createdAt = Clock.System.now(),
            )
            return when (pair.mode) {
                SyncMode.BACKUP -> {
                    val summary = BackupEngine(hasher, logStore, debugLog = debugLog)
                        .run(syncPair, source, target)
                    recordRun(pair, startedAt, backup = summary)
                    summary.describe()
                }
                SyncMode.TWO_WAY -> {
                    val summary = TwoWaySyncEngine(hasher, logStore, stateStore, debugLog = debugLog)
                        .run(syncPair, source, target)
                    recordRun(pair, startedAt, twoWay = summary)
                    summary.describe()
                }
            }
        } catch (e: Exception) {
            debugLog.error("PairRunner", "run failed for pair ${pair.id}", e)
            recordRun(pair, startedAt, error = e.message ?: e::class.simpleName ?: "run failed")
            throw e
        } finally {
            openSftp.forEach { runCatching { it.close() } }
        }
    }

    private suspend fun recordRun(
        pair: StoredPair,
        startedAt: Instant,
        backup: BackupRunSummary? = null,
        twoWay: TwoWayRunSummary? = null,
        error: String? = null,
    ) {
        val failedFiles = backup?.failedFiles ?: twoWay?.failedFiles ?: 0
        val status = when {
            error != null -> RunStatus.FAILED
            failedFiles > 0 -> RunStatus.PARTIAL
            else -> RunStatus.SUCCESS
        }
        runRecordStore.append(
            RunRecord(
                id = UUID.randomUUID().toString(),
                syncPairId = pair.id,
                syncPairName = pair.name,
                startedAt = startedAt,
                finishedAt = Clock.System.now(),
                status = status,
                scannedFiles = backup?.scannedFiles ?: twoWay?.scannedFiles ?: 0,
                uploadedFiles = backup?.uploadedFiles ?: twoWay?.uploadedFiles ?: 0,
                downloadedFiles = twoWay?.downloadedFiles ?: 0,
                deletedFiles = backup?.deletedFiles ?: twoWay?.deletedFiles ?: 0,
                skippedFiles = backup?.skippedFiles ?: twoWay?.unchangedFiles ?: 0,
                conflictFiles = twoWay?.conflictFiles ?: 0,
                failedFiles = failedFiles,
                uploadedBytes = backup?.uploadedBytes ?: twoWay?.uploadedBytes ?: 0,
                downloadedBytes = twoWay?.downloadedBytes ?: 0,
                errorMessage = error,
            ),
        )
    }

    override fun close() {
        if (clientLazy.isInitialized()) client.close()
    }

    private suspend fun createBackend(
        pair: StoredPair,
        endpoint: StoredEndpoint,
        side: String,
        credentials: SideCredentials,
        openSftp: MutableList<SftpBackend>,
    ): Backend = when (endpoint.type) {
        BackendType.LOCAL -> {
            val root = DocumentFile.fromTreeUri(appContext, Uri.parse(endpoint.location))
                ?: throw IllegalStateException("Invalid $side local folder")
            SafLocalBackend(appContext, root)
        }
        BackendType.WEBDAV -> {
            val password = credentials.password
                ?: secretStore.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                ?: if (side == TARGET_SIDE) secretStore.get(secretKey(pair.id)) else null
            WebDavBackend(client, endpoint.location, endpoint.username, password)
        }
        BackendType.FILEN_IO -> {
            val username = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("Filen email is missing for the $side side")
            val password = credentials.password
                ?: secretStore.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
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
                        ?: secretStore.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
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
                        ?: secretStore.get(credentialSecretKey(pair.id, side, CredentialKind.PRIVATE_KEY))
                        ?: throw MissingCredentialException(
                            "SFTP private key is missing for the $side side; enter it and save it in Keystore",
                        ),
                    privateKeyPassphrase = credentials.privateKeyPassphrase
                        ?: secretStore.get(
                            credentialSecretKey(pair.id, side, CredentialKind.PRIVATE_KEY_PASSPHRASE),
                        ),
                    hostKeyFingerprint = fingerprint,
                    rootPath = endpoint.rootPath.ifBlank { "/" },
                )
            }
            SftpBackend(config).also { openSftp.add(it) }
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
    }
}
