package wattsync.app

import android.app.Application
import android.content.ClipData
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import wattsync.core.log.DebugLevel
import wattsync.core.log.DebugLogEntry
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus
import wattsync.core.log.TransferLogEntry
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application
    private val services = AppServices.of(application)
    private val pairStore = services.pairs
    private val logStore = services.transferLog
    private val secretStore = services.secrets

    val pairs = mutableStateListOf<StoredPair>()
    val logEntries = mutableStateListOf<TransferLogEntry>()
    val debugLogEntries = mutableStateListOf<DebugLogEntry>()
    val debugLogEnabled = mutableStateOf(services.debugLogEnabled)
    val presets = mutableStateListOf<BackendPreset>()
    val runRecords = mutableStateListOf<RunRecord>()
    val totalRuns = mutableStateOf(0)
    val successfulRuns = mutableStateOf(0)
    val failedRuns = mutableStateOf(0)
    val totalBytesTransferred = mutableStateOf(0L)
    val runningPairId = mutableStateOf<String?>(null)
    val lastSummary = mutableStateOf<String?>(null)
    val errorMessage = mutableStateOf<String?>(null)
    val warningMessage = mutableStateOf<String?>(null)

    init {
        pairs.addAll(pairStore.load())
        refreshLog()
        if (debugLogEnabled.value) refreshDebugLog()
        refreshPresets()
        refreshDashboard()
    }

    fun refreshDashboard() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val records = services.runRecords.recentRuns(limit = DASHBOARD_RUN_LIMIT)
                runRecords.clear()
                runRecords.addAll(records)
                totalRuns.value = records.size
                successfulRuns.value = records.count { it.status == RunStatus.SUCCESS }
                failedRuns.value = records.count { it.status == RunStatus.FAILED }
                totalBytesTransferred.value = records.sumOf { it.uploadedBytes + it.downloadedBytes }
            } catch (e: Exception) {
                errorMessage.value = "Could not read the run history: ${e.message ?: "unknown error"}"
            }
        }
    }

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
            } catch (e: Exception) {
                errorMessage.value = "Could not save the preset: ${e.message ?: "unknown error"}"
            }
        }
    }

    fun removePreset(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                services.presets.remove(id)
                refreshPresets()
            } catch (e: Exception) {
                errorMessage.value = "Could not delete the preset: ${e.message ?: "unknown error"}"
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
                errorMessage.value = "Could not read the presets: ${e.message ?: "unknown error"}"
            }
        }
    }

    fun addPair(request: AddPairRequest) {
        val pair = StoredPair(
            id = UUID.randomUUID().toString(),
            name = request.name,
            sourceTreeUri = request.source.location,
            targetUrl = request.target.location,
            username = request.target.username,
            deletionPolicy = request.deletionPolicy,
            mode = request.mode,
            conflictPolicy = request.conflictPolicy,
            schedule = request.schedule,
            allowMassDeletion = request.allowMassDeletion,
            sourceVault = request.sourceVault,
            targetVault = request.targetVault,
            vaultMode = request.vaultMode,
            sourceEndpoint = request.source,
            targetEndpoint = request.target,
        )
        pairs.add(pair)
        pairStore.save(pairs.toList())
        viewModelScope.launch(Dispatchers.IO) {
            if (request.sourceVault && request.sourceVaultPassphrase != null) {
                secretStore.put(
                    vaultSecretKey(pair.id, PairRunner.SOURCE_SIDE),
                    request.sourceVaultPassphrase,
                )
            }
            if (request.targetVault && request.targetVaultPassphrase != null) {
                secretStore.put(
                    vaultSecretKey(pair.id, PairRunner.TARGET_SIDE),
                    request.targetVaultPassphrase,
                )
            }
            storeCredentials(pair.id, request.source, PairRunner.SOURCE_SIDE, request.credentials, true, request.saveCredentials)
            storeCredentials(pair.id, request.target, PairRunner.TARGET_SIDE, request.credentials, false, request.saveCredentials)
        }
        PairScheduler.schedule(context, pair)
    }

    fun removePair(id: String) {
        pairs.removeAll { it.id == id }
        pairStore.save(pairs.toList())
        PairScheduler.cancel(context, id)
        viewModelScope.launch(Dispatchers.IO) {
            secretStore.remove(secretKey(id))
            secretStore.remove(vaultSecretKey(id, PairRunner.SOURCE_SIDE))
            secretStore.remove(vaultSecretKey(id, PairRunner.TARGET_SIDE))
            for (side in listOf(PairRunner.SOURCE_SIDE, PairRunner.TARGET_SIDE)) {
                for (kind in CredentialKind.entries) {
                    secretStore.remove(credentialSecretKey(id, side, kind))
                }
            }
        }
    }

    fun runPair(pair: StoredPair, credentials: RunCredentials, saveCredentials: Boolean) {
        if (runningPairId.value != null) return
        runningPairId.value = pair.id
        errorMessage.value = null
        warningMessage.value = null
        lastSummary.value = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                storeCredentials(pair.id, pair.sourceConfig(), PairRunner.SOURCE_SIDE, credentials, true, saveCredentials)
                storeCredentials(pair.id, pair.targetConfig(), PairRunner.TARGET_SIDE, credentials, false, saveCredentials)
                lastSummary.value = PairRunner(services, services.debugLog()).run(pair, credentials)
            } catch (e: RunAlreadyInProgressException) {
                warningMessage.value = "This pair is already running (scheduled run in progress)."
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Run failed"
            } finally {
                runningPairId.value = null
                refreshLog()
                refreshDashboard()
            }
        }
    }

    fun clearHistory(pair: StoredPair) {
        if (runningPairId.value == pair.id) {
            warningMessage.value = "A sync run for this pair is in progress; clear the history after it finishes."
            return
        }
        errorMessage.value = null
        warningMessage.value = null
        lastSummary.value = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                PairRunner(services, services.debugLog()).clearHistory(pair.id)
                lastSummary.value =
                    "Cleared the sync history of \"${pair.name}\"; the next run is a full sync."
            } catch (e: RunAlreadyInProgressException) {
                warningMessage.value =
                    "A sync run for this pair is in progress; clear the history after it finishes."
            } catch (e: Exception) {
                errorMessage.value = "Could not clear the sync history: ${e.message ?: "unknown error"}"
            } finally {
                refreshLog()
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
                    .entries(minLevel, limit = 500)
                    .sortedByDescending { it.timestamp }
                debugLogEntries.clear()
                debugLogEntries.addAll(entries)
            } catch (e: Exception) {
                errorMessage.value = "Could not read the debug log: ${e.message ?: "unknown error"}"
            }
        }
    }

    fun clearDebugLog() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                services.debugLog().clear()
                refreshDebugLog()
            } catch (e: Exception) {
                errorMessage.value = "Could not clear the debug log: ${e.message ?: "unknown error"}"
            }
        }
    }

    fun exportDebugLog(): Intent? {
        val file = services.debugLogFile
        if (!file.exists()) return null
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "wattsync debug log")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun refreshLog() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val entries = logStore.allEntries().sortedByDescending { it.timestamp }.take(200)
                logEntries.clear()
                logEntries.addAll(entries)
            } catch (e: Exception) {
                errorMessage.value = "Could not read the transfer log: ${e.message ?: "unknown error"}"
            }
        }
    }

    companion object {
        const val DASHBOARD_RUN_LIMIT = 100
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
            BackendType.FILEN_IO -> if (password != null) {
                secretStore.put(credentialSecretKey(pairId, side, CredentialKind.PASSWORD), password)
            }
            BackendType.MEGA_IO -> if (password != null) {
                secretStore.put(credentialSecretKey(pairId, side, CredentialKind.PASSWORD), password)
            }
            BackendType.PROTON_DRIVE -> if (password != null) {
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
}
