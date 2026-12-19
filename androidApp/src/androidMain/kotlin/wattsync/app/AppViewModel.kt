package wattsync.app

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.local.SafLocalBackend
import wattsync.core.log.FileTransferLogStore
import wattsync.core.log.TransferLogEntry
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.sync.BackupEngine
import wattsync.core.webdav.WebDavBackend

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application
    private val pairStore = PairStore(context)
    private val logStore = FileTransferLogStore(File(context.filesDir, "transfer-log.jsonl"))
    private val engine = BackupEngine(MessageDigestHasher(), logStore)
    private val client = HttpClient(OkHttp)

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
    ) {
        val pair = StoredPair(
            id = UUID.randomUUID().toString(),
            name = name,
            sourceTreeUri = sourceTreeUri,
            targetUrl = targetUrl,
            username = username,
            deletionPolicy = deletionPolicy,
        )
        pairs.add(pair)
        pairStore.save(pairs.toList())
    }

    fun removePair(id: String) {
        pairs.removeAll { it.id == id }
        pairStore.save(pairs.toList())
    }

    fun runPair(pair: StoredPair, password: String?) {
        if (runningPairId.value != null) return
        runningPairId.value = pair.id
        errorMessage.value = null
        lastSummary.value = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val root = DocumentFile.fromTreeUri(context, Uri.parse(pair.sourceTreeUri))
                    ?: throw IllegalStateException("Invalid source folder")
                val source = SafLocalBackend(context, root)
                val target = WebDavBackend(client, pair.targetUrl, pair.username, password)
                val syncPair = SyncPair(
                    id = pair.id,
                    name = pair.name,
                    source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
                    target = EndpointRef(BackendType.WEBDAV, "webdav", pair.targetUrl, SideEncryption.PLAIN),
                    mode = SyncMode.BACKUP,
                    conflictPolicy = ConflictPolicy.SOURCE_WINS,
                    deletionPolicy = pair.deletionPolicy,
                    passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
                    schedule = null,
                    createdAt = Clock.System.now(),
                )
                val summary = engine.run(syncPair, source, target)
                lastSummary.value =
                    "Uploaded ${summary.uploadedFiles}, skipped ${summary.skippedFiles}, " +
                        "deleted ${summary.deletedFiles}, versioned ${summary.versionedFiles}, " +
                        "failed ${summary.failedFiles}"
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
