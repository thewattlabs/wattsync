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
    )

    /**
     * The record for a file whose content this run never held.
     *
     * A scan knows a digest and a size and nothing else, so a two-way run can record what it saw without reading
     * the file again. The depth fields stay `null`, which the check reports as "not recorded" rather than as a
     * match — the honest answer for a file nothing has read since.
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

    private fun ByteArray.head(): ByteArray =
        if (size <= VerifyEngine.SAMPLE_BYTES) this else copyOfRange(0, VerifyEngine.SAMPLE_BYTES)

    private fun ByteArray.tail(): ByteArray =
        if (size <= VerifyEngine.SAMPLE_BYTES) this else copyOfRange(size - VerifyEngine.SAMPLE_BYTES, size)
}
