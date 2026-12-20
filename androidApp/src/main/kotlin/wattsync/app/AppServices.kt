package wattsync.app

import android.content.Context
import java.io.File
import wattsync.core.log.FileTransferLogStore
import wattsync.core.secrets.AndroidKeystoreSecretStore
import wattsync.core.state.FileSyncStateStore
import wattsync.core.sync.PairRunLock

/**
 * The app's durable stores, created once per process.
 *
 * Each of these keeps its own cache of one file, so two of them over the same file do not see each
 * other's writes and the second one to save overwrites the first: a run in `PairRunner` and a save
 * from `AppViewModel` used to hold separate instances of the sync state and the transfer log. One
 * provider, handed to both, is what makes a write visible everywhere it is read.
 */
class AppServices private constructor(val context: Context) {

    val pairs = PairStore(context)
    val transferLog = FileTransferLogStore(File(context.filesDir, TRANSFER_LOG_FILE))
    val syncState = FileSyncStateStore(File(context.filesDir, SYNC_STATE_FILE))
    val secrets = AndroidKeystoreSecretStore(context)
    val runLock = PairRunLock(File(context.filesDir, LOCKS_DIR))

    companion object {
        const val TRANSFER_LOG_FILE = "transfer-log.jsonl"
        const val SYNC_STATE_FILE = "sync-state.json"
        const val LOCKS_DIR = "locks"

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
