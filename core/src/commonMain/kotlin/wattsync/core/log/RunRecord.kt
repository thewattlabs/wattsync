package wattsync.core.log

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** What a run did: moved files, or checked them. */
enum class RunKind {
    TRANSFER,
    VERIFY,
}

enum class RunStatus {
    SUCCESS,
    PARTIAL,
    FAILED,
}

/**
 * What one run of one pair did. It is derived from the engine's summary rather than from the
 * transfer log, so the dashboard can answer "how did the last runs go" without reading every
 * per-file record, and it survives the log being cleared.
 */
@Serializable
data class RunRecord(
    val id: String,
    val syncPairId: String,
    val syncPairName: String,
    @Serializable(with = InstantIsoSerializer::class)
    val startedAt: Instant,
    @Serializable(with = InstantIsoSerializer::class)
    val finishedAt: Instant,
    val status: RunStatus,
    val scannedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val downloadedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val conflictFiles: Int = 0,
    val failedFiles: Int = 0,
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0,
    val errorMessage: String? = null,
    /** `TRANSFER` for a sync or backup run, `VERIFY` for an integrity check, which moved nothing. */
    val kind: RunKind = RunKind.TRANSFER,
    /** Files an integrity check looked at, and the two answers that are not a difference. */
    val checkedFiles: Int = 0,
    val mismatchedFiles: Int = 0,
    val unknownFiles: Int = 0,
) {
    val durationMillis: Long
        get() = (finishedAt - startedAt).inWholeMilliseconds
}
