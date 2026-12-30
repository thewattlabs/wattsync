package wattsync.core.state

import kotlinx.serialization.Serializable
import wattsync.core.spi.ProviderDigestKind

/**
 * What this app last vouched for, per path and side.
 *
 * The transfer log is a history of operations and the sync baseline is a picture of two sides; neither is a
 * record of what a file is *supposed* to contain that survives a log compaction or a *Clear history*. This is
 * that record, and it is what makes a verify pass a comparison instead of a survey: hashing a file proves
 * nothing unless there is a value to compare it with, and comparing two sides proves nothing when both are
 * damaged the same way.
 *
 * [sha256] is the digest every file gets, because the engines already compute it before writing. The other
 * fields exist for the depths that need them and are `null` for a record written before that depth shipped —
 * `null` is "not recorded", never "matched".
 */
@Serializable
data class DigestRecord(
    /** SHA-256 of the plaintext this app wrote, or of what the source held at that moment. */
    val sha256: String,
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
    val recordedAtEpochMillis: Long,
    /** Set when a provider declares a BLAKE3 and this app could compute one, which is the honest cross-check. */
    val blake3Hex: String? = null,
    /** Set when a provider declares a SHA-512. */
    val sha512Hex: String? = null,
    /** SHA-256 of the first and last [wattsync.core.sync.VerifyEngine.SAMPLE_BYTES] of the file. */
    val headSha256: String? = null,
    val tailSha256: String? = null,
    /**
     * How many bytes each entry of [chunkSha256] covers, apart from the last, which is shorter when the file does not
     * divide evenly.
     *
     * `null` together with [chunkSha256] is a record written before chunk digests existed: `FULL` then reads the whole
     * file, which is what it did before, and says so. A pass can only resume at a chunk boundary against a record that
     * carries both.
     */
    val chunkBytes: Long? = null,
    /**
     * SHA-256 of each chunk of the file, in order, collected as the bytes were written.
     *
     * This is what makes a stopped `FULL` pass resumable: a whole-file digest has no half to continue from, while a
     * chunk that hashes to the value recorded here is a proof that stands on its own.
     */
    val chunkSha256: List<String>? = null,
    /** What the provider itself declared when this record was last confirmed, and in what kind. */
    val providerDigest: String? = null,
    val providerDigestKind: ProviderDigestKind? = null,
    /**
     * Whether [providerDigest] was ever compared against a digest this app computed from the bytes it sent.
     *
     * `false` means the recorded value is the provider's own word compared only with the provider's earlier
     * word: it detects a change, not a lie. `SPECS.md` §13 states that limit where a user can read it.
     */
    val crossChecked: Boolean = false,
)

/** A depth's bookkeeping for one pair and side, kept only by [VerifyEngine]'s resumable `FULL` pass. */
@Serializable
data class VerifyCursor(
    val side: String,
    val lastPath: String,
    val coveredBytes: Long,
    val totalBytes: Long,
    val startedAtEpochMillis: Long,
    /**
     * How far into [lastPath] the pass that wrote this cursor had read when the budget stopped it.
     *
     * `0` is either "stopped between files" or "was reading this file from its start"; anything else says the pass
     * stopped inside the file, and always at a chunk boundary — see [DigestRecord.chunkBytes] — because that is the only
     * place a later pass can pick up from. Against a record that carries chunk digests, and on a backend that answers
     * `Backend.readRange`, the next pass reads the chunks after this offset and nothing before it. Otherwise it reads the
     * file again from byte 0, finishes it whatever the budget says, and says so in the log: either "this record carries
     * no chunk digests" or "this backend cannot read a range". What the offset buys there is the opposite of quiet: the
     * difference between "the run covered this much of one large file" and "the run read the same bytes twice", stated
     * where a reader can see it. Cursors written before this column decode as `0`.
     */
    val byteOffset: Long = 0L,
)

/**
 * Where a pair remembers what it wrote, so a later run can tell what it holds now.
 *
 * Keyed by pair and side, like the change cursors and for the same reason: two pairs can point at one account,
 * and "this pair wrote this file" is a fact about the pair, not about the backend.
 */
interface DigestManifestStore {

    /** Every record of [pairId], per side and path. Absent is empty, and a corrupt file is empty rather than fatal. */
    suspend fun allForPair(pairId: String): Map<PairSide, Map<String, DigestRecord>>

    suspend fun record(pairId: String, side: PairSide, path: String, record: DigestRecord)

    /** Forgets one path, after a delete or a move that took it off that side. */
    suspend fun forget(pairId: String, side: PairSide, path: String)

    /** Forgets every path of [pairId], on both sides, and its cursor. Other pairs are untouched. */
    suspend fun clearForPair(pairId: String)

    suspend fun cursor(pairId: String, side: PairSide): VerifyCursor?

    suspend fun putCursor(pairId: String, side: PairSide, cursor: VerifyCursor)

    suspend fun clearCursor(pairId: String, side: PairSide)
}

class InMemoryDigestManifestStore : DigestManifestStore {

    private val records = mutableMapOf<Pair<String, PairSide>, MutableMap<String, DigestRecord>>()
    private val cursors = mutableMapOf<Pair<String, PairSide>, VerifyCursor>()

    override suspend fun allForPair(pairId: String): Map<PairSide, Map<String, DigestRecord>> =
        PairSide.entries.mapNotNull { side ->
            records[pairId to side]?.let { side to it.toMap() }
        }.toMap()

    override suspend fun record(pairId: String, side: PairSide, path: String, record: DigestRecord) {
        records.getOrPut(pairId to side) { mutableMapOf() }[path] = record
    }

    override suspend fun forget(pairId: String, side: PairSide, path: String) {
        records[pairId to side]?.remove(path)
    }

    override suspend fun clearForPair(pairId: String) {
        records.keys.removeAll { it.first == pairId }
        cursors.keys.removeAll { it.first == pairId }
    }

    override suspend fun cursor(pairId: String, side: PairSide): VerifyCursor? = cursors[pairId to side]

    override suspend fun putCursor(pairId: String, side: PairSide, cursor: VerifyCursor) {
        cursors[pairId to side] = cursor
    }

    override suspend fun clearCursor(pairId: String, side: PairSide) {
        cursors.remove(pairId to side)
    }
}
