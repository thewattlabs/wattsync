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
    VERIFY,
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
    /**
     * A digest of the bytes as they sit on the encrypted side, when an engine knows it.
     *
     * No engine writes one: every writer states the plaintext digest (`plaintextSha256`) and leaves this `null`,
     * because the hash a check compares is over plaintext on both sides — the one thing a Cryptomator vault's random
     * per-file content keys do not change. The field stays for lines written by earlier versions and because dropping a
     * column from a line-oriented log is a migration, not a cleanup; a non-null value here is still decoded and kept.
     */
    val ciphertextSha256: String?,
    val result: TransferResult,
    val errorMessage: String?,
    val durationMillis: Long,
    /**
     * What the file was supposed to hash to, when the entry is a finding rather than a transfer.
     *
     * A verify pass reports both sides of a disagreement so the row can be read without the debug log; older
     * lines decode with `null`, which is also the value every transfer writes.
     */
    val expectedSha256: String? = null,
    /**
     * Why the run decided what this row says, when the decision is not visible in the rest of it.
     *
     * A skip states the answer it was given — `unchanged since the last upload` — so a skip nobody expected can be
     * explained from the log rather than guessed at. Lines written before this column decode with `null`, and a `null`
     * is left out of what is written, so a row this version writes still reads on one that predates it.
     */
    val reason: String? = null,
)

interface TransferLogStore {
    suspend fun append(entry: TransferLogEntry)

    suspend fun entriesForPair(pairId: String): List<TransferLogEntry>

    suspend fun allEntries(): List<TransferLogEntry>

    /**
     * Removes [pairId]'s entries and keeps every other pair's, including records this version
     * cannot decode: an unreadable line may belong to another pair, and dropping it would delete
     * history that is not ours to delete.
     */
    suspend fun clearForPair(pairId: String)
}

class InMemoryTransferLogStore : TransferLogStore {
    private val entries = mutableListOf<TransferLogEntry>()

    override suspend fun append(entry: TransferLogEntry) {
        entries.add(entry)
    }

    override suspend fun entriesForPair(pairId: String): List<TransferLogEntry> =
        entries.filter { it.syncPairId == pairId }

    override suspend fun allEntries(): List<TransferLogEntry> = entries.toList()

    override suspend fun clearForPair(pairId: String) {
        entries.removeAll { it.syncPairId == pairId }
    }
}

object TransferLogCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(entry: TransferLogEntry): String = json.encodeToString(TransferLogEntry.serializer(), entry)

    fun decode(line: String): TransferLogEntry = json.decodeFromString(TransferLogEntry.serializer(), line)
}
