package wattsync.app

import android.app.Application
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import wattsync.core.log.FileTransferLogStore
import wattsync.core.log.TransferLogEntry
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode
import wattsync.core.secrets.AndroidKeystoreSecretStore

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application
    private val pairStore = PairStore(context)
    private val logStore = FileTransferLogStore(File(context.filesDir, "transfer-log.jsonl"))
    private val secretStore = AndroidKeystoreSecretStore(context)
    private val pairRunner = PairRunner(context)

    val pairs = mutableStateListOf<StoredPair>()
    val logEntries = mutableStateListOf<TransferLogEntry>()
    val runningPairId = mutableStateOf<String?>(null)
    val lastSummary = mutableStateOf<String?>(null)
    val errorMessage = mutableStateOf<String?>(null)

    init {
        pairs.addAll(pairStore.load())
        refreshLog()
    }

    fun addPair(
        name: String,
        sourceTreeUri: String,
        targetUrl: String,
        username: String?,
        deletionPolicy: DeletionPolicy,
        mode: SyncMode,
        conflictPolicy: ConflictPolicy,
        schedule: Schedule?,
        sourceVault: Boolean,
        targetVault: Boolean,
        vaultMode: VaultMode,
        sourceVaultPassphrase: String?,
        targetVaultPassphrase: String?,
    ) {
        val pair = StoredPair(
            id = UUID.randomUUID().toString(),
            name = name,
            sourceTreeUri = sourceTreeUri,
            targetUrl = targetUrl,
            username = username,
            deletionPolicy = deletionPolicy,
            mode = mode,
            conflictPolicy = conflictPolicy,
            schedule = schedule,
            sourceVault = sourceVault,
            targetVault = targetVault,
            vaultMode = vaultMode,
        )
        pairs.add(pair)
        pairStore.save(pairs.toList())
        viewModelScope.launch(Dispatchers.IO) {
            if (sourceVault && sourceVaultPassphrase != null) {
                secretStore.put(vaultSecretKey(pair.id, PairRunner.SOURCE_SIDE), sourceVaultPassphrase)
            }
            if (targetVault && targetVaultPassphrase != null) {
                secretStore.put(vaultSecretKey(pair.id, PairRunner.TARGET_SIDE), targetVaultPassphrase)
            }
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
        }
    }

    fun runPair(pair: StoredPair, password: String?, savePassword: Boolean) {
        if (runningPairId.value != null) return
        runningPairId.value = pair.id
        errorMessage.value = null
        lastSummary.value = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (savePassword && password != null && pair.username != null) {
                    secretStore.put(secretKey(pair.id), password)
                }
                lastSummary.value = pairRunner.run(pair, password)
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Run failed"
            } finally {
                runningPairId.value = null
                refreshLog()
            }
        }
    }

    fun refreshLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val entries = logStore.allEntries().sortedByDescending { it.timestamp }.take(200)
            logEntries.clear()
            logEntries.addAll(entries)
        }
    }
}
