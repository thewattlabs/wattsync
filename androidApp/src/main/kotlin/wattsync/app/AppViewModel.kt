package wattsync.app

import android.app.Application
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import wattsync.app.ui.UiAction
import wattsync.app.ui.UiMessage
import wattsync.app.ui.UiText
import wattsync.app.ui.UiText.Count
import wattsync.app.ui.UiText.Raw
import wattsync.app.ui.text
import wattsync.core.log.DebugLevel
import wattsync.core.log.DebugLogEntry
import wattsync.core.log.RunKind
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus
import wattsync.core.log.TransferLogEntry
import wattsync.core.spi.listChildren
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.PairHistory
import wattsync.core.sync.RunAlreadyInProgressException

/**
 * Everything the screens read and every action they can take.
 *
 * Two rules shaped it. Messages are [UiText] rather than sentences, so the view model holds no English and the device's
 * locale decides the wording. And a run is a [Job] the user can stop: progress is reported as the log grows, because
 * that is the only count a run can honestly give before it has finished discovering the work.
 */
/** How much the manifest knows about a pair, which is what an integrity check has to compare against. */
data class ManifestSummary(val files: Int, val bytes: Long)

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application
    private val services = AppServices.of(application)
    private val pairStore = services.pairs
    private val logStore = services.transferLog
    private val secretStore = services.secrets
    private val runRecordStore = services.runRecords

    val pairs = mutableStateListOf<StoredPair>()
    val logEntries = mutableStateListOf<TransferLogEntry>()
    val debugLogEntries = mutableStateListOf<DebugLogEntry>()
    val debugLogEnabled = mutableStateOf(services.debugLogEnabled)
    val presets = mutableStateListOf<BackendPreset>()
    val runRecords = mutableStateListOf<RunRecord>()
    val lastRunByPair = mutableStateMapOf<String, RunRecord>()
    val lastVerifyByPair = mutableStateMapOf<String, RunRecord>()
    val totalRuns = mutableStateOf(0)
    val successfulRuns = mutableStateOf(0)
    val failedRuns = mutableStateOf(0)
    val totalBytesTransferred = mutableStateOf(0L)
    val runningPairId = mutableStateOf<String?>(null)

    val messages = MutableSharedFlow<UiMessage>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private var runJob: Job? = null
    private var refreshJob: Job? = null

    /**
     * The listener this view model installs, held so `onCleared` can take it back only if it is still its own.
     *
     * A rotation clears the old view model after the new one exists often enough that unconditional removal would
     * silence a live log for a screen that is still on.
     */
    private val liveEntryListener: (TransferLogEntry) -> Unit = { entry -> onLiveEntry(entry) }

    init {
        pairs.addAll(pairStore.load())
        refreshLog()
        if (debugLogEnabled.value) refreshDebugLog()
        refreshPresets()
        refreshDashboard()
        RunActivity.listener = liveEntryListener
        refreshJob = viewModelScope.launch {
            while (isActive) {
                delay(REFRESH_INTERVAL_MS)
                refreshDashboard()
            }
        }
    }

    val editor = mutableStateOf<PairEditorState?>(null)
    val connectionTest = mutableStateOf<ConnectionTestState?>(null)
    val fingerprintFetch = mutableStateOf<FingerprintState?>(null)

    fun notificationsAllowed(): Boolean = RunNotifier.canNotify(context)

    fun beginEditing(pair: StoredPair?) {
        editor.value = PairEditorState.from(pair)
        connectionTest.value = null
        fingerprintFetch.value = null
    }

    fun endEditing() {
        editor.value = null
        connectionTest.value = null
        fingerprintFetch.value = null
    }

    fun saveEditor() {
        val state = editor.value ?: return
        savePair(state.toRequest())
        endEditing()
    }

    fun testEndpoint(
        endpoint: StoredEndpoint,
        side: String,
        credentials: RunCredentials,
        vault: Boolean,
        vaultPassphrase: String?,
    ) {
        connectionTest.value = ConnectionTestState(running = true)
        viewModelScope.launch(Dispatchers.IO) {
            val probe = StoredPair(
                id = CONNECTION_TEST_ID,
                name = CONNECTION_TEST_ID,
                sourceTreeUri = endpoint.location,
                targetUrl = endpoint.location,
                username = endpoint.username,
                deletionPolicy = wattsync.core.model.DeletionPolicy.KEEP_ON_TARGET,
                sourceVault = vault && side == PairRunner.SOURCE_SIDE,
                targetVault = vault && side == PairRunner.TARGET_SIDE,
            )
            var opened: OpenedBackend? = null
            try {
                opened = BackendFactory(services).open(
                    pair = probe,
                    endpoint = endpoint,
                    side = side,
                    credentials = credentials,
                    allowVaultCreation = false,
                    vaultPassphrase = vaultPassphrase,
                )
                opened.backend.listChildren("")
                connectionTest.value = ConnectionTestState(false, text(R.string.editor_test_ok))
            } catch (e: Exception) {
                connectionTest.value =
                    ConnectionTestState(false, text(R.string.editor_test_failed, describe(e)))
            } finally {
                runCatching { opened?.close() }
            }
        }
    }

    fun fetchSftpFingerprint(host: String, port: Int) {
        fingerprintFetch.value = FingerprintState(running = true)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val value = wattsync.core.sftp.SftpHostKeyProbe.fetchFingerprint(host, port)
                fingerprintFetch.value = FingerprintState(
                    running = false,
                    fingerprint = value,
                    message = text(R.string.endpoint_sftp_fetch_ok, value),
                )
            } catch (e: Exception) {
                fingerprintFetch.value = FingerprintState(
                    running = false,
                    message = text(R.string.endpoint_sftp_fetch_failed, describe(e)),
                )
            }
        }
    }

    fun refreshDashboard() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val records = runRecordStore.recentRuns(limit = DASHBOARD_RUN_LIMIT)
                runRecords.clear()
                runRecords.addAll(records)
                lastRunByPair.clear()
                lastVerifyByPair.clear()
                records.forEach { record ->
                    if (record.kind == RunKind.VERIFY) {
                        if (!lastVerifyByPair.containsKey(record.syncPairId)) {
                            lastVerifyByPair[record.syncPairId] = record
                        }
                    } else if (!lastRunByPair.containsKey(record.syncPairId)) {
                        lastRunByPair[record.syncPairId] = record
                    }
                }
                val transfers = records.filter { it.kind == RunKind.TRANSFER }
                totalRuns.value = transfers.size
                successfulRuns.value = transfers.count { it.status == RunStatus.SUCCESS }
                failedRuns.value = transfers.count { it.status == RunStatus.FAILED }
                totalBytesTransferred.value = transfers.sumOf { it.uploadedBytes + it.downloadedBytes }
            } catch (e: Exception) {
                emit(text(R.string.error_read_runs, describe(e)))
            }
        }
    }

    fun refreshLog() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val entries = logStore.allEntries().sortedByDescending { it.timestamp }.take(LOG_ENTRY_LIMIT)
                logEntries.clear()
                logEntries.addAll(entries)
            } catch (e: Exception) {
                emit(text(R.string.error_read_log, describe(e)))
            }
        }
    }

    fun logEntriesFor(pairId: String?): List<TransferLogEntry> =
        if (pairId == null) logEntries.toList() else logEntries.filter { it.syncPairId == pairId }

    fun savePreset(endpoint: StoredEndpoint, name: String) {
        val preset = endpoint.toPreset(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            createdAtEpochMillis = Clock.System.now().toEpochMilliseconds(),
        )
        viewModelScope.launch(Dispatchers.IO) {
            try {
                services.presets.put(preset)
                refreshPresets()
                emit(text(R.string.msg_saved, preset.name))
            } catch (e: Exception) {
                emit(text(R.string.error_save_preset, describe(e)))
            }
        }
    }

    fun removePreset(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = presets.firstOrNull { it.id == id }?.name.orEmpty()
                services.presets.remove(id)
                refreshPresets()
                emit(text(R.string.msg_preset_deleted, name))
            } catch (e: Exception) {
                emit(text(R.string.error_delete_preset, describe(e)))
            }
        }
    }

    fun refreshPresets() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val stored = services.presets.all()
                presets.clear()
                presets.addAll(stored)
            } catch (e: Exception) {
                emit(text(R.string.error_read_presets, describe(e)))
            }
        }
    }

    fun savePair(request: AddPairRequest) {
        val existing = request.id?.let { id -> pairs.firstOrNull { it.id == id } }
        val pair = StoredPair(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = request.name.trim(),
            sourceTreeUri = request.source.location,
            targetUrl = request.target.location,
            username = request.target.username,
            deletionPolicy = request.deletionPolicy,
            mode = request.mode,
            conflictPolicy = request.conflictPolicy,
            schedule = request.schedule,
            enabled = request.enabled,
            allowMassDeletion = request.allowMassDeletion,
            sourceVault = request.sourceVault,
            targetVault = request.targetVault,
            vaultMode = request.vaultMode,
            sourceEndpoint = request.source,
            targetEndpoint = request.target,
            verifyDepth = existing?.verifyDepth,
        )
        if (existing == null) {
            pairs.add(pair)
        } else {
            val index = pairs.indexOfFirst { it.id == pair.id }
            if (index >= 0) pairs[index] = pair
        }
        pairStore.save(pairs.toList())
        viewModelScope.launch(Dispatchers.IO) {
            storeVaultPassphrases(pair, request)
            storeCredentials(
                pair.id,
                request.source,
                PairRunner.SOURCE_SIDE,
                request.credentials,
                source = true,
                save = request.saveCredentials,
            )
            storeCredentials(
                pair.id,
                request.target,
                PairRunner.TARGET_SIDE,
                request.credentials,
                source = false,
                save = request.saveCredentials,
            )
            PairScheduler.apply(context, pair)
            if (pair.scheduled && !RunNotifier.canNotify(context)) {
                emit(text(R.string.msg_notifications_off))
            }
            emit(text(R.string.msg_pair_saved, pair.name))
        }
    }

    fun setPairEnabled(id: String, enabled: Boolean) {
        val pair = pairs.firstOrNull { it.id == id } ?: return
        val updated = pair.copy(enabled = enabled)
        val index = pairs.indexOfFirst { it.id == id }
        if (index >= 0) pairs[index] = updated
        pairStore.save(pairs.toList())
        PairScheduler.apply(context, updated)
        emit(text(if (enabled) R.string.msg_resumed else R.string.msg_paused, updated.name))
    }

    fun removePair(id: String) {
        val pair = pairs.firstOrNull { it.id == id } ?: return
        if (runningPairId.value == pair.id) {
            emit(text(R.string.msg_run_in_progress))
            return
        }
        pairs.removeAll { it.id == id }
        pairStore.save(pairs.toList())
        PairScheduler.cancel(context, id)
        viewModelScope.launch(Dispatchers.IO) {
            serverKeysFor(pair.id).forEach { key -> secretStore.remove(key) }
            try {
                forgetHistory(pair.id)
            } catch (e: RunAlreadyInProgressException) {
                emit(text(R.string.msg_run_in_progress))
            } catch (e: Exception) {
                emit(text(R.string.error_clear_history, describe(e)))
            }
            refreshLog()
            refreshDashboard()
            emit(text(R.string.msg_removed, pair.name))
        }
    }

    fun runPair(pair: StoredPair, credentials: RunCredentials, saveCredentials: Boolean) {
        if (runningPairId.value != null) {
            emit(text(R.string.pairs_run_running_other))
            return
        }
        runningPairId.value = pair.id
        runJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                storeCredentials(
                    pair.id,
                    pair.sourceConfig(),
                    PairRunner.SOURCE_SIDE,
                    credentials,
                    source = true,
                    save = saveCredentials,
                )
                storeCredentials(
                    pair.id,
                    pair.targetConfig(),
                    PairRunner.TARGET_SIDE,
                    credentials,
                    source = false,
                    save = saveCredentials,
                )
                val summary = PairRunner(services, services.debugLog()).run(pair, credentials)
                emit(
                    UiMessage(
                        text = text(R.string.msg_run_finished, pair.name, summary),
                        action = UiAction.OPEN_LOG,
                        actionLabel = text(R.string.action_view_log),
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                emit(UiMessage(text(R.string.msg_run_cancelled)))
                throw e
            } catch (e: RunAlreadyInProgressException) {
                emit(text(R.string.msg_run_in_progress))
            } catch (e: Exception) {
                emit(
                    UiMessage(
                        text = Raw(describe(e)),
                        action = UiAction.OPEN_LOG,
                        actionLabel = text(R.string.action_view_log),
                    ),
                )
            } finally {
                runningPairId.value = null
                refreshLog()
                refreshDashboard()
            }
        }
    }

    /**
     * Checks a pair at [depth], without moving anything.
     *
     * It shares the one-run-at-a-time slot with a transfer, because both open the same backends and one of them
     * writes what the other reads. Progress is reported the same way a run reports it, from the log entries the
     * engine writes, so the screen does not have to know which of the two is running.
     *
     * [notifyOnDamage] makes a finding arrive as a notification as well as a message: a check outlives the sheet that
     * started it, and the user who asked for one and then put the phone down is exactly who a silent finding fails.
     * A scheduled check announces its findings the same way, through `VerifyWorker`.
     */
    fun verifyPair(
        pair: StoredPair,
        depth: IntegrityDepth,
        credentials: RunCredentials,
        saveCredentials: Boolean,
        notifyOnDamage: Boolean = false,
    ) {
        if (runningPairId.value != null) {
            emit(text(R.string.pairs_run_running_other))
            return
        }
        runningPairId.value = pair.id
        runJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                storeCredentials(
                    pair.id,
                    pair.sourceConfig(),
                    PairRunner.SOURCE_SIDE,
                    credentials,
                    source = true,
                    save = saveCredentials,
                )
                storeCredentials(
                    pair.id,
                    pair.targetConfig(),
                    PairRunner.TARGET_SIDE,
                    credentials,
                    source = false,
                    save = saveCredentials,
                )
                val summary = PairRunner(services, services.debugLog()).verify(pair, depth, credentials = credentials)
                if (notifyOnDamage && summary.differences > 0) {
                    RunNotifier.notifyVerifyFoundDamage(context, pair.id, pair.name, summary.differences)
                }
                emit(
                    UiMessage(
                        text = text(R.string.msg_verify_finished, pair.name, summary.describe()),
                        action = UiAction.OPEN_LOG,
                        actionLabel = text(R.string.action_view_log),
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                emit(UiMessage(text(R.string.msg_run_cancelled)))
                throw e
            } catch (e: RunAlreadyInProgressException) {
                emit(text(R.string.msg_run_in_progress))
            } catch (e: Exception) {
                emit(
                    UiMessage(
                        text = Raw(describe(e)),
                        action = UiAction.OPEN_LOG,
                        actionLabel = text(R.string.action_view_log),
                    ),
                )
            } finally {
                runningPairId.value = null
                refreshLog()
                refreshDashboard()
            }
        }
    }

    fun cancelRun() {
        runJob?.cancel()
    }

    fun clearHistory(pair: StoredPair) {
        if (runningPairId.value == pair.id) {
            emit(text(R.string.msg_run_in_progress))
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                forgetHistory(pair.id)
                emit(text(R.string.msg_cleared_history, pair.name))
            } catch (e: RunAlreadyInProgressException) {
                emit(text(R.string.msg_run_in_progress))
            } catch (e: Exception) {
                emit(text(R.string.error_clear_history, describe(e)))
            } finally {
                refreshLog()
                refreshDashboard()
            }
        }
    }

    fun setDebugLogEnabled(enabled: Boolean) {
        services.debugLogEnabled = enabled
        debugLogEnabled.value = enabled
        refreshDebugLog()
    }

    fun refreshDebugLog(minLevel: DebugLevel = DebugLevel.DEBUG) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val entries = services.debugLog()
                    .entries(minLevel, limit = DEBUG_ENTRY_LIMIT)
                    .sortedByDescending { it.timestamp }
                debugLogEntries.clear()
                debugLogEntries.addAll(entries)
            } catch (e: Exception) {
                emit(text(R.string.error_read_debug, describe(e)))
            }
        }
    }

    fun clearDebugLog() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                services.debugLog().clear()
                refreshDebugLog()
            } catch (e: Exception) {
                emit(text(R.string.error_clear_debug, describe(e)))
            }
        }
    }

    fun exportDebugLog(): android.content.Intent? {
        val file = services.debugLogFile
        if (!file.exists()) return null
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        return android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            putExtra(android.content.Intent.EXTRA_SUBJECT, "wattsync debug log")
            clipData = android.content.ClipData.newRawUri(file.name, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * What the manifest holds for one pair, for the sheet's estimate.
     *
     * It is a read of app-private state, not of a backend: the sizes were recorded when the files were written, so
     * showing a user what a check will cost never connects to anything.
     */
    suspend fun loadDigestSummary(pairId: String): ManifestSummary {
        val perSide = services.digests.allForPair(pairId)
        val records = perSide.values.flatMap { it.values }
        return ManifestSummary(files = records.size, bytes = records.sumOf { it.sizeBytes })
    }

    /** Stores the depth a user picked, so the next check does not ask again. */
    fun rememberVerifyDepth(pair: StoredPair, depth: IntegrityDepth) {
        val index = pairs.indexOfFirst { it.id == pair.id }
        if (index < 0) return
        val updated = pairs[index].copy(verifyDepth = depth)
        pairs[index] = updated
        pairStore.save(pairs.toList())
    }

    fun lastRunFor(pairId: String): RunRecord? = lastRunByPair[pairId]

    /** The pair's last integrity check, which is not its last run: one moved files and the other did not. */
    fun lastVerifyFor(pairId: String): RunRecord? = lastVerifyByPair[pairId]

    fun hasRunInProgress(): Boolean = runningPairId.value != null

    /** The run happening to this pair right now, whether a screen started it or `WorkManager` did. */
    fun activeRun(pairId: String): ActiveRun? = RunActivity.active[pairId]

    /** This pair's counters, while it is running. */
    fun progressFor(pairId: String): RunProgress? = RunActivity.progress[pairId]

    /** Whether this view model holds the job, which is the only case in which `Cancel` can do anything. */
    fun ownsRun(pairId: String): Boolean = runningPairId.value == pairId

    /**
     * One entry the run just wrote, put at the top of the list.
     *
     * The store has it already — the engine appended it before this was called — so this is a view of the truth, not a
     * cache of it, and the reload at the end of a run reconciles the two.
     */
    private fun onLiveEntry(entry: TransferLogEntry) {
        logEntries.add(0, entry)
        while (logEntries.size > LOG_ENTRY_LIMIT) logEntries.removeAt(logEntries.lastIndex)
    }

    override fun onCleared() {
        if (RunActivity.listener === liveEntryListener) RunActivity.listener = null
        refreshJob?.cancel()
        super.onCleared()
    }

    private suspend fun forgetHistory(pairId: String) {
        PairHistory.clear(
            pairId,
            services.runLock,
            services.syncState,
            logStore,
            runRecordStore,
            services.changeCursors,
            services.digests,
        )
    }

    private fun serverKeysFor(pairId: String): List<String> = buildList {
        add(secretKey(pairId))
        add(vaultSecretKey(pairId, PairRunner.SOURCE_SIDE))
        add(vaultSecretKey(pairId, PairRunner.TARGET_SIDE))
        for (side in listOf(PairRunner.SOURCE_SIDE, PairRunner.TARGET_SIDE)) {
            for (kind in CredentialKind.entries) {
                add(credentialSecretKey(pairId, side, kind))
            }
        }
    }

    private suspend fun storeVaultPassphrases(pair: StoredPair, request: AddPairRequest) {
        if (pair.sourceVault) {
            request.sourceVaultPassphrase?.let {
                secretStore.put(vaultSecretKey(pair.id, PairRunner.SOURCE_SIDE), it)
            }
        } else {
            secretStore.remove(vaultSecretKey(pair.id, PairRunner.SOURCE_SIDE))
        }
        if (pair.targetVault) {
            request.targetVaultPassphrase?.let {
                secretStore.put(vaultSecretKey(pair.id, PairRunner.TARGET_SIDE), it)
            }
        } else {
            secretStore.remove(vaultSecretKey(pair.id, PairRunner.TARGET_SIDE))
        }
    }

    private suspend fun storeCredentials(
        pairId: String,
        endpoint: StoredEndpoint,
        side: String,
        credentials: RunCredentials,
        source: Boolean,
        save: Boolean,
    ) {
        if (!save) return
        val password = if (source) credentials.sourcePassword else credentials.targetPassword
        val privateKey = if (source) credentials.sourcePrivateKey else credentials.targetPrivateKey
        val passphrase = if (source) {
            credentials.sourcePrivateKeyPassphrase
        } else {
            credentials.targetPrivateKeyPassphrase
        }
        when (endpoint.type) {
            BackendType.LOCAL -> Unit
            BackendType.WEBDAV -> if (endpoint.username != null && password != null) {
                secretStore.put(credentialSecretKey(pairId, side, CredentialKind.PASSWORD), password)
            }
            BackendType.FILEN_IO,
            BackendType.SMB,
            BackendType.MEGA_IO,
            BackendType.PROTON_DRIVE,
            -> if (password != null) {
                secretStore.put(credentialSecretKey(pairId, side, CredentialKind.PASSWORD), password)
            }
            BackendType.SFTP -> when (endpoint.authMode) {
                SftpAuthMode.PASSWORD -> if (password != null) {
                    secretStore.put(credentialSecretKey(pairId, side, CredentialKind.PASSWORD), password)
                }
                SftpAuthMode.PRIVATE_KEY -> {
                    if (privateKey != null) {
                        secretStore.put(credentialSecretKey(pairId, side, CredentialKind.PRIVATE_KEY), privateKey)
                    }
                    if (passphrase != null) {
                        secretStore.put(
                            credentialSecretKey(pairId, side, CredentialKind.PRIVATE_KEY_PASSPHRASE),
                            passphrase,
                        )
                    }
                }
            }
        }
    }

    private fun emit(message: UiMessage) {
        messages.tryEmit(message)
    }

    private fun emit(message: UiText) {
        messages.tryEmit(UiMessage(message))
    }

    companion object {
        const val DASHBOARD_RUN_LIMIT = 100
        const val LOG_ENTRY_LIMIT = 500
        const val DEBUG_ENTRY_LIMIT = 500
        const val REFRESH_INTERVAL_MS = 20_000L
        const val CONNECTION_TEST_ID = "connection-test"

        fun describe(e: Exception): String = e.message ?: e::class.simpleName ?: "unknown error"
    }
}
