package wattsync.core.log

import kotlin.time.Instant
import kotlinx.serialization.Serializable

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
) {
    val durationMillis: Long
        get() = (finishedAt - startedAt).inWholeMilliseconds
}
