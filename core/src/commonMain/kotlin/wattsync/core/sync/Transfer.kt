package wattsync.core.sync

import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import wattsync.core.hash.DigestKind
import wattsync.core.hash.DigestSink
import wattsync.core.hash.Hasher
import wattsync.core.hash.HeadTail
import wattsync.core.spi.Backend
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.spi.STREAM_BUFFER_BYTES

/**
 * What a run knows about a file after moving or reading it: the digest it recorded, and the slices a sample check needs.
 *
 * A whole-file copy produced these by slicing a buffer it was holding anyway. A streamed one cannot, so the digest and
 * the head and tail are collected on the way past and travel together — a caller should never be able to record a
 * digest without the slices that belong with it, or the other way round.
 */
internal data class FileDigest(
    val sha256: String,
    val sizeBytes: Long,
    val headSha256: String,
    val tailSha256: String,
    /** The provider's own digest, when a witness will be compared against it. */
    val blake3Hex: String? = null,
    val sha512Hex: String? = null,
    /**
     * SHA-256 of each chunk of the file, in order.
     *
     * Collected on the way past for the same reason as the whole-file digest: a resumed `FULL` check compares these
     * instead of re-reading, and a record that had to hold the file to produce them would defeat the point. The size a
     * chunk covers travels with them, because a record that names one without the other is a record nothing can
     * compare against.
     */
    val chunkSha256: List<String> = emptyList(),
    /** How many bytes each entry of [chunkSha256] covers, or `null` when this digest carries no chunk boundaries. */
    val chunkBytes: Long? = null,
)

/**
 * Hashes one file without holding it, streaming when the backend can.
 *
 * This is the pass that makes the skip decision honest: the digest is compared against the last successful upload, and
 * only a file that differs is read again to be copied. On an unchanged tree that is one read per file — the same I/O a
 * whole-file run did — without the buffer that made a large file an out-of-memory waiting to happen.
 */
internal suspend fun digestOf(
    backend: Backend,
    path: String,
    hasher: Hasher,
    witnessKind: ProviderDigestKind? = null,
    onBytes: (read: Long) -> Unit = {},
): FileDigest {
    val streaming = backend.streaming
    if (streaming == null) return digestOfWholeFile(backend, path, hasher, witnessKind)

    val source = streaming.openSource(path)
    val sha = hasher.incremental(DigestKind.SHA256)
    val compared = comparedDigestKind(witnessKind)
    val witness = compared?.let { hasher.incremental(it) }
    val headTail = HeadTail()
    val chunks = ChunkDigests(hasher)
    var failure: Throwable? = null
    try {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            coroutineContext.ensureActive()
            val read = source.read(buffer, 0, buffer.size)
            if (read <= 0) break
            sha.update(buffer, 0, read)
            witness?.update(buffer, 0, read)
            headTail.update(buffer, 0, read)
            chunks.update(buffer, 0, read)
            onBytes(headTail.totalBytes)
        }
    } catch (e: Throwable) {
        failure = e
        throw e
    } finally {
        closeQuietly(source, failure)
    }
    return FileDigest(
        sha256 = sha.finishHex(),
        sizeBytes = headTail.totalBytes,
        headSha256 = hasher.sha256Hex(headTail.headBytes()),
        tailSha256 = hasher.sha256Hex(headTail.tailBytes()),
        blake3Hex = witnessHex(witness, compared, DigestKind.BLAKE3),
        sha512Hex = witnessHex(witness, compared, DigestKind.SHA512),
        chunkSha256 = chunks.finish(),
        chunkBytes = VerifyEngine.CHUNK_BYTES.toLong(),
    )
}

/**
 * Copies [path] from [source] to [target], staged at [stagingPath], streaming when both ends can.
 *
 * The sink is the staged path in every engine, so a failed copy leaves the final path untouched and [Backend.move] is
 * what commits it. When either end declines streaming the copy falls back to one buffer for the whole file, which is
 * what the app did before streams existed — correctness never depends on the transport, only the ceiling does.
 */
internal suspend fun copyInto(
    source: Backend,
    target: Backend,
    path: String,
    stagingPath: String,
    hasher: Hasher,
    witnessKind: ProviderDigestKind? = null,
    onBytes: (Long) -> Unit = {},
): FileDigest {
    val sourceStream = source.streaming
    val targetStream = target.streaming
    if (sourceStream == null || targetStream == null) {
        return copyWhole(source, target, path, stagingPath, hasher, witnessKind)
    }

    val sha = hasher.incremental(DigestKind.SHA256)
    val compared = comparedDigestKind(witnessKind)
    val witness = compared?.let { hasher.incremental(it) }
    val headTail = HeadTail()
    val chunks = ChunkDigests(hasher)
    val input = sourceStream.openSource(path)
    var failure: Throwable? = null
    try {
        val output = targetStream.openSink(stagingPath)
        try {
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer, 0, buffer.size)
                if (read <= 0) break
                output.write(buffer, 0, read)
                sha.update(buffer, 0, read)
                witness?.update(buffer, 0, read)
                headTail.update(buffer, 0, read)
                chunks.update(buffer, 0, read)
                onBytes(headTail.totalBytes)
            }
            output.close()
        } catch (e: Throwable) {
            abortQuietly(output, e)
            throw e
        }
    } catch (e: Throwable) {
        failure = e
        throw e
    } finally {
        closeQuietly(input, failure)
    }
    return FileDigest(
        sha256 = sha.finishHex(),
        sizeBytes = headTail.totalBytes,
        headSha256 = hasher.sha256Hex(headTail.headBytes()),
        tailSha256 = hasher.sha256Hex(headTail.tailBytes()),
        blake3Hex = witnessHex(witness, compared, DigestKind.BLAKE3),
        sha512Hex = witnessHex(witness, compared, DigestKind.SHA512),
        chunkSha256 = chunks.finish(),
        chunkBytes = VerifyEngine.CHUNK_BYTES.toLong(),
    )
}

private suspend fun digestOfWholeFile(
    backend: Backend,
    path: String,
    hasher: Hasher,
    witnessKind: ProviderDigestKind?,
): FileDigest {
    val bytes = backend.read(path)
    return wholeFileDigest(bytes, hasher, witnessKind)
}

private suspend fun copyWhole(
    source: Backend,
    target: Backend,
    path: String,
    stagingPath: String,
    hasher: Hasher,
    witnessKind: ProviderDigestKind?,
): FileDigest {
    val bytes = source.read(path)
    target.write(stagingPath, bytes)
    return wholeFileDigest(bytes, hasher, witnessKind)
}

private fun wholeFileDigest(bytes: ByteArray, hasher: Hasher, witnessKind: ProviderDigestKind?): FileDigest = FileDigest(
    sha256 = hasher.sha256Hex(bytes),
    sizeBytes = bytes.size.toLong(),
    headSha256 = hasher.sha256Hex(bytes.copyOfRange(0, minOf(SAMPLE_BYTES, bytes.size))),
    tailSha256 = hasher.sha256Hex(bytes.copyOfRange(maxOf(0, bytes.size - SAMPLE_BYTES), bytes.size)),
    blake3Hex = if (comparedDigestKind(witnessKind) == DigestKind.BLAKE3) hasher.blake3Hex(bytes) else null,
    sha512Hex = if (comparedDigestKind(witnessKind) == DigestKind.SHA512) hasher.sha512Hex(bytes) else null,
    chunkSha256 = chunkDigestsOf(hasher, bytes),
    chunkBytes = VerifyEngine.CHUNK_BYTES.toLong(),
)

/**
 * The digest to compute for a provider that declares [kind], or `null` when this app cannot compute it.
 *
 * A record only ever stores a `BLAKE3` or a `SHA-512` from a witness, because those are the two kinds this app can
 * compare against what the provider says. A token (`PROVIDER_ETAG`), a provider's own manifest (`PROVIDER_MANIFEST`) and
 * a checksum this app does not implement (`CRC64`, `MD5`) are recorded as the provider's answer and never recomputed —
 * so asking for one costs nothing here rather than a second pass over every byte whose answer is then discarded.
 */
private fun comparedDigestKind(kind: ProviderDigestKind?): DigestKind? = when (kind) {
    ProviderDigestKind.BLAKE3 -> DigestKind.BLAKE3
    ProviderDigestKind.SHA512 -> DigestKind.SHA512
    else -> null
}

private fun witnessHex(sink: DigestSink?, computed: DigestKind?, wanted: DigestKind): String? =
    if (computed == wanted) sink?.finishHex() else null

/** Closes a source without letting its failure replace the one being unwound, which `finally` would otherwise do. */
private suspend fun closeQuietly(source: ByteSource, cause: Throwable?) {
    try {
        source.close()
    } catch (e: Exception) {
        cause?.addSuppressed(e)
    }
}

/** Abandons a sink without letting its failure replace the one being unwound. */
private suspend fun abortQuietly(sink: ByteSink, cause: Throwable) {
    try {
        sink.abort()
    } catch (e: Exception) {
        cause.addSuppressed(e)
    }
}

/** How much of each end a digest record samples; the same slice `VerifyEngine` compares. */
private const val SAMPLE_BYTES: Int = 4096
