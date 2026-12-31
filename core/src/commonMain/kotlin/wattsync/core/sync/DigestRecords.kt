package wattsync.core.sync

import kotlin.time.Clock
import wattsync.core.hash.Hasher
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.state.DigestRecord

/**
 * Builds the manifest entry for bytes a run has just written.
 *
 * It lives here rather than in either engine because both write files and both must record the same thing: a
 * record that one engine filled in a way the other could not compare would make the integrity check's answer depend
 * on which mode the pair happens to be in.
 *
 * The extra digests are computed only when a provider will be compared against them. `witnessKind` is the target
 * backend's declared digest, so a filen side gets a BLAKE3 worth cross-checking and an SMB side is not charged a
 * second and third pass over every file it stores. The head and tail are always recorded: they are two small reads
 * over bytes already in memory, and they are what makes the `SAMPLE` depth possible at all.
 *
 * The chunk digests are always recorded, because they are what makes a stopped `FULL` pass resumable rather than a
 * reason to read the file twice: they are computed from bytes this class already has (or a copy already fed past), and
 * they cost one extra SHA-256 per chunk and nothing in I/O.
 */
internal object DigestRecords {

    fun of(
        hasher: Hasher,
        bytes: ByteArray,
        sha256: String,
        modifiedAtEpochMillis: Long?,
        witnessKind: ProviderDigestKind?,
        clock: Clock = Clock.System,
    ): DigestRecord = DigestRecord(
        sha256 = sha256,
        sizeBytes = bytes.size.toLong(),
        modifiedAtEpochMillis = modifiedAtEpochMillis,
        recordedAtEpochMillis = clock.now().toEpochMilliseconds(),
        blake3Hex = if (witnessKind == ProviderDigestKind.BLAKE3) hasher.blake3Hex(bytes) else null,
        sha512Hex = if (witnessKind == ProviderDigestKind.SHA512) hasher.sha512Hex(bytes) else null,
        headSha256 = hasher.sha256Hex(bytes.head()),
        tailSha256 = hasher.sha256Hex(bytes.tail()),
        chunkBytes = VerifyEngine.CHUNK_BYTES.toLong(),
        chunkSha256 = chunkDigestsOf(hasher, bytes),
    )

    /**
     * The digest a record already stands for, for a path this run never read.
     *
     * A record whose size and modification time still match the source's is the digest a read would produce, so the
     * pre-filter that skips the read still has a value to write back and to log.
     */
    fun digestOf(record: DigestRecord): FileDigest = FileDigest(
        sha256 = record.sha256,
        sizeBytes = record.sizeBytes,
        headSha256 = record.headSha256.orEmpty(),
        tailSha256 = record.tailSha256.orEmpty(),
        blake3Hex = record.blake3Hex,
        sha512Hex = record.sha512Hex,
        // The chunk digests a record already carries are evidence this run did not have to re-derive, so a pre-filter
        // that writes the record back keeps them: dropping them here is what made every skipped file un-resumable.
        chunkSha256 = record.chunkSha256.orEmpty(),
        chunkBytes = record.chunkBytes,
    )

    /**
     * The record for bytes that were hashed as they moved, which is the streamed copy's shape.
     *
     * Nothing here needs the content: the digest and the two slices were collected on the way past, and the provider's
     * digest (when one was asked for) came from the same pass. That is the whole point — a run can record what it wrote
     * without ever holding it.
     */
    fun of(
        digest: FileDigest,
        modifiedAtEpochMillis: Long?,
        clock: Clock = Clock.System,
    ): DigestRecord = DigestRecord(
        sha256 = digest.sha256,
        sizeBytes = digest.sizeBytes,
        modifiedAtEpochMillis = modifiedAtEpochMillis,
        recordedAtEpochMillis = clock.now().toEpochMilliseconds(),
        blake3Hex = digest.blake3Hex,
        sha512Hex = digest.sha512Hex,
        // An empty slice means "this pass did not hold the bytes", which is `null` in a record: storing `""` would read
        // as a recording and make the next sample check compare a real hash against nothing.
        headSha256 = digest.headSha256.ifEmpty { null },
        tailSha256 = digest.tailSha256.ifEmpty { null },
        chunkBytes = digest.chunkSha256.boundary(digest.sizeBytes, digest.chunkBytes),
        chunkSha256 = digest.chunkSha256.takeIf { digest.chunkSha256.boundaryKnown(digest.sizeBytes) },
    )

    /**
     * The record for a file whose content this run never held.
     *
     * A scan knows a digest and a size and nothing else, so a two-way run can record what it saw without reading
     * the file again. The depth fields stay `null`, which the check reports as "not recorded" rather than as a
     * match — the honest answer for a file nothing has read since. The chunk digests stay absent for the same reason:
     * a `FULL` pass over such a record reads the whole file and says so.
     */
    fun fromState(
        sha256: String,
        sizeBytes: Long,
        modifiedAtEpochMillis: Long?,
        clock: Clock = Clock.System,
    ): DigestRecord = DigestRecord(
        sha256 = sha256,
        sizeBytes = sizeBytes,
        modifiedAtEpochMillis = modifiedAtEpochMillis,
        recordedAtEpochMillis = clock.now().toEpochMilliseconds(),
    )

    /**
     * The chunk size this record may state, or `null` when it has no chunk boundaries to state.
     *
     * "Both fields or neither" is the invariant `chunkPlan()` relies on: a record that names a chunk size with no digests
     * for it is one a check has to ignore, so it is better not written at all.
     */
    private fun List<String>.boundary(sizeBytes: Long, carried: Long?): Long? =
        if (boundaryKnown(sizeBytes)) carried ?: VerifyEngine.CHUNK_BYTES.toLong() else null

    /** A file of no bytes has no chunks and is still fully described by one; anything else needs the digests. */
    private fun List<String>.boundaryKnown(sizeBytes: Long): Boolean = isNotEmpty() || sizeBytes == 0L

    private fun ByteArray.head(): ByteArray =
        if (size <= VerifyEngine.SAMPLE_BYTES) this else copyOfRange(0, VerifyEngine.SAMPLE_BYTES)

    private fun ByteArray.tail(): ByteArray =
        if (size <= VerifyEngine.SAMPLE_BYTES) this else copyOfRange(size - VerifyEngine.SAMPLE_BYTES, size)
}
