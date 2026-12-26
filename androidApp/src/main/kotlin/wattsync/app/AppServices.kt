package wattsync.app

import android.content.Context
import io.ktor.client.HttpClient
import java.io.File
import wattsync.core.log.DebugLog
import wattsync.core.log.FileDebugLog
import wattsync.core.log.FileRunRecordStore
import wattsync.core.log.FileTransferLogStore
import wattsync.core.log.NoOpDebugLog
import wattsync.core.secrets.AndroidKeystoreSecretStore
import wattsync.core.state.FileBackendPresetStore
import wattsync.core.state.FileChangeCursorStore
import wattsync.core.state.FileDigestManifestStore
import wattsync.core.state.FileSyncStateStore
import wattsync.core.sync.PairRunLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The app's durable stores, created once per process.
 *
 * Each of these keeps its own cache of one file, so two of them over the same file do not see each
 * other's writes and the second one to save overwrites the first: a run in `PairRunner` and a save
 * from `AppViewModel` used to hold separate instances of the sync state and the transfer log. One
 * provider, handed to both, is what makes a write visible everywhere it is read.
 *
 * The HTTP client lives here for the same reason: whoever needs sockets asks the process for them
 * instead of building a second pool with its own timeouts.
 */
class AppServices private constructor(val context: Context) {

    /**
     * A process-lived scope for cleanups that must outlive the screen that started them.
     *
     * Closing a backend is suspending because a socket close is, and a view model being torn down is not a reason to
     * block the main thread for it: `onCleared` hands the close to this scope and returns.
     */
    val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        RunNotifier.ensureChannel(context)
    }

    val pairs = PairStore(context)
    val transferLog = FileTransferLogStore(File(context.filesDir, TRANSFER_LOG_FILE))
    val syncState = FileSyncStateStore(File(context.filesDir, SYNC_STATE_FILE))

    /**
     * Where each pair stands in each side's change log, so the run after a restart asks what changed instead of walking
     * the tree again — which for Proton is the traversal its rules forbid.
     */
    val changeCursors = FileChangeCursorStore(File(context.filesDir, CHANGE_CURSORS_FILE))

    /**
     * What each run wrote, per pair and side, so a later pass can tell what a side holds now.
     *
     * It is not the transfer log: the log is compacted, trimmed and cleared with the pair's history, and this
     * survives all three because a verify pass needs an expectation that outlives a history.
     */
    val digests = FileDigestManifestStore(File(context.filesDir, DIGESTS_FILE))
    val presets = FileBackendPresetStore(File(context.filesDir, PRESETS_FILE))
    val runRecords = FileRunRecordStore(File(context.filesDir, RUN_RECORDS_FILE))
    val secrets = AndroidKeystoreSecretStore(context)
    val runLock = PairRunLock(File(context.filesDir, LOCKS_DIR))

    /**
     * One client for the whole process, created on first use and never closed by a screen: the
     * backend layer keeps connections open across a browsing session and a run, and closing the
     * client when a `ViewModel` goes away would cut the sockets a running sync is using.
     */
    val http: HttpClient by lazy { newHttpClient() }

    val debugLogFile = File(File(context.filesDir, DEBUG_DIR), DEBUG_LOG_FILE)

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Off unless the user turns it on: the log records file paths and server names, so it is not
     * something to start writing because the app happens to be running.
     */
    var debugLogEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEBUG_LOG_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DEBUG_LOG_ENABLED, value).apply()
        }

    fun debugLog(): DebugLog = if (debugLogEnabled) FileDebugLog(debugLogFile) else NoOpDebugLog

    companion object {
        const val TRANSFER_LOG_FILE = "transfer-log.jsonl"
        const val SYNC_STATE_FILE = "sync-state.json"
        const val CHANGE_CURSORS_FILE = "change-cursors.json"
        const val DIGESTS_FILE = "digests.json"
        const val LOCKS_DIR = "locks"
        const val DEBUG_DIR = "debug"
        const val DEBUG_LOG_FILE = "debug-log.jsonl"
        const val PREFS_NAME = "wattsync"
        const val KEY_DEBUG_LOG_ENABLED = "debug-log-enabled"
        const val PRESETS_FILE = "backend-presets.json"
        const val RUN_RECORDS_FILE = "run-records.json"

        @Volatile
        private var instance: AppServices? = null

        fun of(context: Context): AppServices {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: AppServices(context.applicationContext).also { instance = it }
            }
        }
    }
}
