package wattsync.app

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.Closeable
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.DebugLog
import wattsync.core.log.NoOpDebugLog
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.BackendException
import wattsync.core.sync.BackupEngine
import wattsync.core.sync.BackupRunSummary
import wattsync.core.sync.PairHistory
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.sync.TwoWayRunSummary
import wattsync.core.sync.TwoWaySyncEngine

class MissingCredentialException(message: String) : BackendException(message)

class PairRunner(
    private val services: AppServices,
    private val debugLog: DebugLog = NoOpDebugLog,
) : Closeable {

    constructor(context: Context, debugLog: DebugLog = NoOpDebugLog) :
        this(AppServices.of(context), debugLog)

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
    private val hasher = MessageDigestHasher()

    suspend fun run(pair: StoredPair, credentials: RunCredentials = RunCredentials()): String =
        runLock.withPairLock(pair.id) { runLocked(pair, credentials) }

    /**
     * Throws [RunAlreadyInProgressException] rather than waiting: a user who asked to clear a
     * history deserves to know a run is using it, not to have the app block for ten minutes.
     */
    suspend fun clearHistory(pairId: String) =
        PairHistory.clear(pairId, runLock, stateStore, logStore, runRecordStore)

    private suspend fun runLocked(pair: StoredPair, credentials: RunCredentials): String {
        val startedAt = Clock.System.now()
        debugLog.info("PairRunner", "run started for pair ${pair.id} mode ${pair.mode}")
        val factory = BackendFactory(services, client)
        val opened = mutableListOf<OpenedBackend>()
        try {
            val sourceConfig = pair.sourceConfig()
            val targetConfig = pair.targetConfig()
            val source = factory.open(pair, sourceConfig, SOURCE_SIDE, credentials, allowVaultCreation = true)
                .also { opened.add(it) }
            val target = factory.open(pair, targetConfig, TARGET_SIDE, credentials, allowVaultCreation = true)
                .also { opened.add(it) }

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
                        .run(syncPair, source.backend, target.backend)
                    recordRun(pair, startedAt, backup = summary)
                    summary.describe()
                }
                SyncMode.TWO_WAY -> {
                    val summary = TwoWaySyncEngine(hasher, logStore, stateStore, debugLog = debugLog)
                        .run(syncPair, source.backend, target.backend)
                    recordRun(pair, startedAt, twoWay = summary)
                    summary.describe()
                }
            }
        } catch (e: Exception) {
            debugLog.error("PairRunner", "run failed for pair ${pair.id}", e)
            recordRun(pair, startedAt, error = e.message ?: e::class.simpleName ?: "run failed")
            throw e
        } finally {
            opened.forEach { openedBackend -> runCatching { openedBackend.close() } }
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

    companion object {
        const val SOURCE_SIDE = "source"
        const val TARGET_SIDE = "target"
    }
}
