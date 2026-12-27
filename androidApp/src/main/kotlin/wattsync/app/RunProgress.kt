package wattsync.app

import wattsync.core.log.RunKind
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult

data class RunProgress(
    val pairId: String,
    /**
     * Which kind of run this is counting, because the two count different things.
     *
     * A transfer has copies, deletions and failures; a check has files examined and files that differ, and no copy
     * count at all. The distinction is carried here rather than inferred from the counters, because a check that has
     * examined nothing yet and a transfer that has copied nothing yet look identical.
     */
    val mode: RunKind = RunKind.TRANSFER,
    val copied: Int = 0,
    val deleted: Int = 0,
    val failed: Int = 0,
    val conflicts: Int = 0,
    val checked: Int = 0,
    /** The file being read or written right now — not the last one finished, which is the log entry's job. */
    val currentPath: String? = null,
    /** That file's size when the run knew it before starting, so the line can say how big the wait is. */
    val currentBytes: Long? = null,
    /** How much of that file has been read or written, when the run is streaming it and can say. */
    val bytesRead: Long = 0,
    /** What that file will be, when the run knows; `null` when the transport does not say. */
    val bytesTotal: Long? = null,
)

/**
 * Passes every entry through to the real log and reports it on the way.
 *
 * A run has no total to divide by before it starts — the engine discovers the work as it goes — so what a run can
 * honestly report is the count of what it has done and the path it is on. This is where those come from, without the
 * engines having to know that anything is watching.
 */
class ProgressReportingLog(
    private val delegate: TransferLogStore,
    private val onEntry: (TransferLogEntry) -> Unit,
) : TransferLogStore {

    override suspend fun append(entry: TransferLogEntry) {
        delegate.append(entry)
        onEntry(entry)
    }

    override suspend fun entriesForPair(pairId: String): List<TransferLogEntry> =
        delegate.entriesForPair(pairId)

    override suspend fun allEntries(): List<TransferLogEntry> = delegate.allEntries()

    override suspend fun clearForPair(pairId: String) = delegate.clearForPair(pairId)
}

fun RunProgress.withEntry(entry: TransferLogEntry): RunProgress {
    val failed = failed + if (entry.result == TransferResult.FAILED) 1 else 0
    val copied = copied + if (entry.result != TransferResult.FAILED &&
        (entry.direction == TransferDirection.UPLOAD || entry.direction == TransferDirection.DOWNLOAD)
    ) {
        1
    } else {
        0
    }
    val deleted = deleted + if (entry.result != TransferResult.FAILED &&
        entry.direction == TransferDirection.DELETE
    ) {
        1
    } else {
        0
    }
    val conflicts = conflicts + if (entry.direction == TransferDirection.CONFLICT) 1 else 0
    val checked = checked + if (entry.direction == TransferDirection.VERIFY) 1 else 0
    return copy(
        copied = copied,
        deleted = deleted,
        failed = failed,
        conflicts = conflicts,
        checked = checked,
        currentPath = entry.relativePath,
        currentBytes = entry.sizeBytes,
        bytesRead = entry.sizeBytes,
        bytesTotal = entry.sizeBytes,
    )
}

/**
 * How much of the file in flight has moved, for the band, or `null` when the run cannot say.
 *
 * A streamed copy knows this; a whole-file read only knows "started" and "finished", and a fraction of nothing would be
 * a lie, so the band keeps its sweep instead.
 */
fun fileFraction(progress: RunProgress): Float? {
    val total = progress.bytesTotal ?: return null
    if (total <= 0) return null
    return (progress.bytesRead.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
}
