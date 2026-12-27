package wattsync.app

import android.content.Context
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.DebugLog
import wattsync.core.log.NoOpDebugLog
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus
import wattsync.core.log.TransferLogStore
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.BackendException
import wattsync.core.sync.BackupEngine
import wattsync.core.sync.BackupRunSummary
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.VerifyBudget
import wattsync.core.sync.VerifyEngine
import wattsync.core.sync.VerifyRunSummary
import wattsync.core.log.RunKind
import wattsync.core.sync.PairHistory
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.sync.RunObserver
import wattsync.core.sync.TwoWayRunSummary
import wattsync.core.sync.TwoWaySyncEngine

class MissingCredentialException(message: String) : BackendException(message)

class PairRunner(
    private val services: AppServices,
    private val debugLog: DebugLog = NoOpDebugLog,
    private val logStore: TransferLogStore = services.transferLog,
) {

    constructor(context: Context, debugLog: DebugLog = NoOpDebugLog) :
        this(AppServices.of(context), debugLog)

    private val runRecordStore = services.runRecords
    private val stateStore = services.syncState
    private val cursors = services.changeCursors
    private val runLock = services.runLock
    private val hasher = MessageDigestHasher()

    suspend fun run(
        pair: StoredPair,
        credentials: RunCredentials = RunCredentials(),
        owner: RunOwner = RunOwner.MANUAL,
    ): String = runLock.withPairLock(pair.id) {
        RunActivity.begin(pair.id, RunKind.TRANSFER, owner)
        try {
            runLocked(pair, credentials)
        } finally {
            RunActivity.end(pair.id)
        }
    }

    /**
     * Checks what one side holds, at the depth the user asked for, and moves nothing.
     *
     * It takes the same per-pair lock as a run, because it reads the same manifest a run writes and the two must
     * not interleave; it is otherwise independent, so a verify can be started on a pair whose schedule is paused.
     */
    suspend fun verify(
        pair: StoredPair,
        depth: IntegrityDepth,
        budget: VerifyBudget = VerifyBudget.Unlimited,
        credentials: RunCredentials = RunCredentials(),
        owner: RunOwner = RunOwner.MANUAL,
    ): VerifyRunSummary = runLock.withPairLock(pair.id) {
        RunActivity.begin(pair.id, RunKind.VERIFY, owner)
        try {
            verifyLocked(pair, depth, budget, credentials)
        } finally {
            RunActivity.end(pair.id)
        }
    }

    /**
     * Throws [RunAlreadyInProgressException] rather than waiting: a user who asked to clear a
     * history deserves to know a run is using it, not to have the app block for ten minutes.
     */
    suspend fun clearHistory(pairId: String) =
        PairHistory.clear(pairId, runLock, stateStore, logStore, runRecordStore, cursors, services.digests)

    /**
     * The log a run writes through: the store, and the counters a screen reads.
     *
     * Both entry points — a screen's run and a worker's — go through here, which is what makes a scheduled run's
     * progress visible without a view model.
     */
    private fun reporting(): TransferLogStore =
        ProgressReportingLog(logStore) { entry -> RunActivity.record(entry) }

    private fun observer(pairId: String): RunObserver =
        object : RunObserver {
            override fun onFileStarted(path: String, sizeBytes: Long?) =
                RunActivity.fileStarted(pairId, path, sizeBytes)

            override fun onBytes(path: String, readBytes: Long, totalBytes: Long?) =
                RunActivity.fileProgress(pairId, readBytes, totalBytes)
        }

    private suspend fun runLocked(pair: StoredPair, credentials: RunCredentials): String {
        val startedAt = Clock.System.now()
        debugLog.info("PairRunner", "run started for pair ${pair.id} mode ${pair.mode}")
        val factory = BackendFactory(services)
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
                schedule = pair.schedule,
                allowMassDeletion = pair.allowMassDeletion,
                createdAt = Clock.System.now(),
            )
            return when (pair.mode) {
                SyncMode.BACKUP -> {
                    val summary = BackupEngine(
                        hasher,
                        reporting(),
                        debugLog = debugLog,
                        cursors = cursors,
                        manifests = services.digests,
                        observer = observer(pair.id),
                    ).run(syncPair, source.backend, target.backend)
                    recordRun(pair, startedAt, backup = summary)
                    summary.describe()
                }
                SyncMode.TWO_WAY -> {
                    val engine = TwoWaySyncEngine(
                        hasher,
                        reporting(),
                        stateStore,
                        debugLog = debugLog,
                        cursors = cursors,
                        manifests = services.digests,
                        observer = observer(pair.id),
                    )
                    val summary = engine.run(syncPair, source.backend, target.backend)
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

    private suspend fun verifyLocked(
        pair: StoredPair,
        depth: IntegrityDepth,
        budget: VerifyBudget,
        credentials: RunCredentials,
    ): VerifyRunSummary {
        val startedAt = Clock.System.now()
        debugLog.info("PairRunner", "verify started for pair ${pair.id} at ${depth.name.lowercase()}")
        val factory = BackendFactory(services)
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
                schedule = pair.schedule,
                allowMassDeletion = pair.allowMassDeletion,
                createdAt = Clock.System.now(),
            )
            val summary = VerifyEngine(
                hasher,
                services.digests,
                reporting(),
                debugLog = debugLog,
                observer = observer(pair.id),
            )
                .run(syncPair, source.backend, target.backend, depth, budget)
            recordRun(pair, startedAt, verify = summary)
            return summary
        } catch (e: Exception) {
            debugLog.error("PairRunner", "verify failed for pair ${pair.id}", e)
            recordRun(pair, startedAt, error = e.message ?: e::class.simpleName ?: "verify failed")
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
        verify: VerifyRunSummary? = null,
        error: String? = null,
    ) {
        val failedFiles = backup?.failedFiles ?: twoWay?.failedFiles ?: 0
        val status = when {
            error != null -> RunStatus.FAILED
            verify != null && verify.differences > 0 -> RunStatus.PARTIAL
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
                kind = if (verify != null) RunKind.VERIFY else RunKind.TRANSFER,
                checkedFiles = verify?.examined ?: 0,
                mismatchedFiles = verify?.let { it.mismatched + it.missing + it.sizeChanged + it.mtimeChanged } ?: 0,
                unknownFiles = verify?.unknown ?: 0,
            ),
        )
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
