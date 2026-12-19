package wattsync.core.log

import kotlinx.datetime.Instant

enum class TransferDirection {
    UPLOAD,
    DOWNLOAD,
    DELETE,
    SKIP,
    CONFLICT,
}

enum class TransferResult {
    SUCCESS,
    FAILED,
    PARTIAL,
}

data class TransferLogEntry(
    val id: Long = 0,
    val syncPairId: String,
    val timestamp: Instant,
    val direction: TransferDirection,
    val relativePath: String,
    val sizeBytes: Long,
    val plaintextSha256: String?,
    val ciphertextSha256: String?,
    val result: TransferResult,
    val errorMessage: String?,
    val durationMillis: Long,
)
