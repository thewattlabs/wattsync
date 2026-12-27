package wattsync.app

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import wattsync.core.log.RunKind
import wattsync.core.log.TransferLogEntry

/** Who started a run, which is the difference between a run the app can cancel and one it cannot. */
enum class RunOwner {
    /** Started from a screen: the view model holds the `Job` and `cancelRun` stops it. */
    MANUAL,

    /** Started by `WorkManager`: only cancelling the work stops it, so no screen offers to. */
    SCHEDULED,
}

/** A run that is happening right now, and what started it. */
data class ActiveRun(val pairId: String, val mode: RunKind, val owner: RunOwner)

/**
 * What the app is doing to a pair at this moment, whoever started it.
 *
 * It exists because the process has two ways to start a run — a screen and `WorkManager` — and only one of them has a
 * view model to hold state. Keeping the state here, in the process rather than in a screen, is what lets a scheduled
 * run show its pill, its band and its counts, and what stops the app from offering `Cancel` for a run it cannot stop.
 *
 * It holds nothing durable: no backend, no context, no file. A process death loses it, and the run record and the
 * transfer log are what a reader finds afterwards.
 */
object RunActivity {

    /** The runs in progress, by pair: two pairs can be running at once, one of them scheduled. */
    val active: SnapshotStateMap<String, ActiveRun> = mutableStateMapOf()

    /** The counters of the run in progress, by pair. */
    val progress: SnapshotStateMap<String, RunProgress> = mutableStateMapOf()

    /**
     * Called with every entry a run writes.
     *
     * The screens that show the log set this while they are alive; the run does not care whether anyone is listening,
     * because the entry has already been persisted by the time this is called.
     */
    var listener: ((TransferLogEntry) -> Unit)? = null

    fun begin(pairId: String, mode: RunKind, owner: RunOwner) {
        active[pairId] = ActiveRun(pairId, mode, owner)
        progress[pairId] = RunProgress(pairId = pairId, mode = mode)
    }

    fun end(pairId: String) {
        active.remove(pairId)
        progress.remove(pairId)
    }

    /** One file finished: the counters move, and whoever is showing the log gets the row. */
    fun record(entry: TransferLogEntry) {
        val current = progress[entry.syncPairId]
        if (current != null) progress[entry.syncPairId] = current.withEntry(entry)
        listener?.invoke(entry)
    }

    /** One file started, which is what the path line shows while the file is still in flight. */
    fun fileStarted(pairId: String, path: String, sizeBytes: Long?) {
        val current = progress[pairId] ?: return
        progress[pairId] = current.copy(currentPath = path, currentBytes = sizeBytes, bytesRead = 0, bytesTotal = sizeBytes)
    }

    /**
     * How far the file in flight has got.
     *
     * It only moves within the file that [fileStarted] named: an out-of-order report from a stream that is closing must
     * not put bytes on the next file's line.
     */
    fun fileProgress(pairId: String, readBytes: Long, totalBytes: Long?) {
        val current = progress[pairId] ?: return
        if (current.currentPath == null) return
        progress[pairId] = current.copy(
            bytesRead = readBytes,
            bytesTotal = totalBytes ?: current.currentBytes,
        )
    }
}
