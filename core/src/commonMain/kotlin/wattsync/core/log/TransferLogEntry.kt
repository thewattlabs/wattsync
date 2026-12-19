package wattsync.core.log

import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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

@Serializable
data class TransferLogEntry(
    val id: Long = 0,
    val syncPairId: String,
    @Serializable(with = InstantIsoSerializer::class)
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

interface TransferLogStore {
    suspend fun append(entry: TransferLogEntry)

    suspend fun entriesForPair(pairId: String): List<TransferLogEntry>

    suspend fun allEntries(): List<TransferLogEntry>
}

class InMemoryTransferLogStore : TransferLogStore {
    private val entries = mutableListOf<TransferLogEntry>()

    override suspend fun append(entry: TransferLogEntry) {
        entries.add(entry)
    }

    override suspend fun entriesForPair(pairId: String): List<TransferLogEntry> =
        entries.filter { it.syncPairId == pairId }

    override suspend fun allEntries(): List<TransferLogEntry> = entries.toList()
}

object TransferLogCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(entry: TransferLogEntry): String = json.encodeToString(TransferLogEntry.serializer(), entry)

    fun decode(line: String): TransferLogEntry = json.decodeFromString(TransferLogEntry.serializer(), line)
}
