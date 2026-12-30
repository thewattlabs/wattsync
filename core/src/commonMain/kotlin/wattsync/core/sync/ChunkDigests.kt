package wattsync.core.sync

import wattsync.core.hash.DigestKind
import wattsync.core.hash.Hasher
import wattsync.core.state.DigestRecord

/**
 * The digest of each chunk of a file, collected while the bytes go past.
 *
 * A whole-file SHA-256 proves a file and cannot be continued: its state is a running hash and nothing here keeps it, so
 * a check that stops inside a file has to read that file again from the beginning. A digest per chunk keeps the same
 * proof — the bytes at a known place hash to a value recorded when they were written — and adds the one thing a running
 * hash cannot offer: a boundary to resume at. A pass that stopped after chunk three reads chunks four onwards and
 * nothing else, and each chunk it does not read was proven when it was written.
 *
 * The chunk size is [VerifyEngine.CHUNK_BYTES], which is Proton's block size: a service that already splits a file into
 * pieces that size prices a range read in exactly those terms, and it is comfortably above any transport's buffer so a
 * chunk is never smaller than the read that fills it.
 *
 * Nothing here holds a file: [update] takes buffers as they arrive, and only the digests of *completed* chunks are kept.
 */
internal class ChunkDigests(
    private val hasher: Hasher,
    private val chunkBytes: Int = VerifyEngine.CHUNK_BYTES,
) {
    private val digests = mutableListOf<String>()
    private var sink = hasher.incremental(DigestKind.SHA256)
    private var filled = 0
    private var finished = false

    init {
        require(chunkBytes >= 1) { "a chunk holds at least one byte" }
    }

    /** Feeds [length] bytes of [buffer], splitting them across chunks where a buffer straddles a boundary. */
    fun update(buffer: ByteArray, offset: Int, length: Int) {
        check(!finished) { "a chunk hasher is finished once" }
        var at = offset
        var left = length
        while (left > 0) {
            val take = minOf(chunkBytes - filled, left)
            sink.update(buffer, at, take)
            filled += take
            at += take
            left -= take
            if (filled == chunkBytes) {
                digests += sink.finishHex()
                sink = hasher.incremental(DigestKind.SHA256)
                filled = 0
            }
        }
    }

    /**
     * The digests collected, with a short last chunk finished.
     *
     * An empty file collects none, which is the honest answer: it has no chunk to compare, and its check is the size it
     * already recorded.
     */
    fun finish(): List<String> {
        if (!finished) {
            if (filled > 0) digests += sink.finishHex()
            filled = 0
            finished = true
        }
        return digests.toList()
    }
}

/** The same digests over bytes a caller is already holding, which is the whole-file copy's shape. */
internal fun chunkDigestsOf(
    hasher: Hasher,
    bytes: ByteArray,
    chunkBytes: Int = VerifyEngine.CHUNK_BYTES,
): List<String> {
    require(chunkBytes >= 1) { "a chunk holds at least one byte" }
    val digests = mutableListOf<String>()
    var at = 0
    while (at < bytes.size) {
        val to = minOf(at + chunkBytes, bytes.size)
        digests += hasher.sha256Hex(bytes.copyOfRange(at, to))
        at = to
    }
    return digests
}

/**
 * What a record's chunk digests say, when they say anything a check can use.
 *
 * A record written before chunk digests existed carries neither field, and one that carries only half of a pair, a
 * non-positive size, or a list that does not add up to the file's own size is *not recorded* rather than nearly right:
 * a check that compared a partial list would declare a file whole after reading some of it.
 */
internal data class ChunkPlan(
    val chunkBytes: Long,
    val digests: List<String>,
) {
    val count: Int get() = digests.size

    /** How many bytes chunk [index] covers: the full size, except the last when the file does not divide evenly. */
    fun lengthOf(index: Int, sizeBytes: Long): Int {
        val remaining = sizeBytes - index * chunkBytes
        return minOf(chunkBytes, remaining).toInt()
    }

    /** The first chunk that is not wholly before [offset]; a resume point is expected to be exactly one. */
    fun chunkAt(offset: Long): Int {
        if (offset <= 0L) return 0
        val index = (offset / chunkBytes).toInt()
        return index.coerceIn(0, digests.size)
    }
}

/** The chunk plan [this] record carries, or `null` when it carries none this app can compare against. */
internal fun DigestRecord.chunkPlan(): ChunkPlan? {
    val size = chunkBytes ?: return null
    val digests = chunkSha256 ?: return null
    if (size <= 0L || size > Int.MAX_VALUE) return null
    val expected = if (sizeBytes <= 0L) 0 else ((sizeBytes + size - 1L) / size).toInt()
    if (digests.size != expected) return null
    if (digests.any { it.isEmpty() }) return null
    return ChunkPlan(chunkBytes = size, digests = digests)
}
