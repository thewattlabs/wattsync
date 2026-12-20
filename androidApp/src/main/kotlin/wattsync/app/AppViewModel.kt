package wattsync.app

import android.app.Application
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import wattsync.core.log.TransferLogEntry
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.model.BackendType

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application
    private val services = AppServices.of(application)
    private val pairStore = services.pairs
    private val logStore = services.transferLog
    private val secretStore = services.secrets

    val pairs = mutableStateListOf<StoredPair>()
    val logEntries = mutableStateListOf<TransferLogEntry>()
    val runningPairId = mutableStateOf<String?>(null)
    val lastSummary = mutableStateOf<String?>(null)
    val errorMessage = mutableStateOf<String?>(null)
    val warningMessage = mutableStateOf<String?>(null)

    init {
        pairs.addAll(pairStore.load())
        refreshLog()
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
                lastSummary.value = PairRunner(context).use { it.run(pair, credentials) }
            } catch (e: RunAlreadyInProgressException) {
                warningMessage.value = "This pair is already running (scheduled run in progress)."
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Run failed"
            } finally {
                runningPairId.value = null
                refreshLog()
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
                PairRunner(services).use { it.clearHistory(pair.id) }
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
