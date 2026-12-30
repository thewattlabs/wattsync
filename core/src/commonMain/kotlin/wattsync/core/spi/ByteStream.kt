package wattsync.core.spi

/**
 * A file being read a buffer at a time.
 *
 * The engines copy, hash and check files that can be larger than the memory they are given, so a backend that can hand
 * out bytes as they arrive does not have to be asked for the whole file. A source is opened by
 * [Streaming.openSource], owns whatever it opened, and must be closed — cleanly or not, [close] is the only exit.
 */
interface ByteSource {

    /**
     * Reads at most [length] bytes into [buffer] at [offset], returning how many were read.
     *
     * [offset] is the position in [buffer] to fill, not a position in the file: a source is a sequence, and its place in
     * it is the source's own business.
     *
     * `0` means the file ended, and keeps meaning it: a caller that loops until `0` is correct. A short read is not an
     * error and not the end — a network transport delivers what it has.
     */
    suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int

    suspend fun close()
}

/**
 * A file being written a buffer at a time.
 *
 * [close] finishes the write and leaves the file readable; [abort] finishes it by leaving nothing behind. A sink is
 * opened on the path the caller names, which is a staged path in every engine, so a failed write never has to be
 * undone at the final one.
 *
 * A sink is finished once. [abort] on a sink that already closed is a no-op — the file [close] produced is what the
 * caller asked for, and a cleanup that ran after a successful write must not delete it. Both finishing calls are safe
 * on a sink whose write already failed, because every engine's `finally` reaches for them.
 */
interface ByteSink {

    /** Writes [length] bytes of [buffer] from [offset]; a sink that cannot hold them has no way to accept part. */
    suspend fun write(buffer: ByteArray, offset: Int, length: Int)

    suspend fun flush()

    suspend fun close()

    /** Stops the write and promises the opened path is gone. A no-op on a sink that already [close]d. */
    suspend fun abort()
}

/**
 * A backend's ability to move a file without holding it.
 *
 * It is a capability a backend may decline, exactly like [Backend.readRange] and [Backend.changeFeed]: `null` from
 * [Backend.streaming] means "not this backend", and the engines fall back to [Backend.read] and [Backend.write], which
 * is what they did before streaming existed. Declining is not an oversight — `BackendCoverageRegistry` makes every
 * backend state which of the two it is.
 *
 * The contract, and what a backend promising this must honour:
 *
 * - [openSource] of an absent path throws [NotFoundException] **at open**. Discovering absence on the first read would
 *   leave a caller holding a source for a file that was never there, and the engines act on the two answers differently.
 * - [openSink] writes to the path it is given and nowhere else: no temporary sibling, no rename it did not promise. The
 *   engines stage, and [Backend.move] is how a staged file becomes the real one.
 * - A source and a sink hold an open transport until they are closed. [ByteSink.abort] and [ByteSource.close] must be
 *   safe to call on a stream that already failed, because every engine's `finally` calls them.
 * - Cancellation is the caller's to check between reads: [copyStream], `Transfer.digestOf` and `Transfer.copyInto` do it
 *   once per buffer, so a cancelled run stops within [STREAM_BUFFER_BYTES] rather than at the end of the file. A backend
 *   that blocks for minutes inside one [ByteSource.read] is allowed by this contract and is why the buffer is small.
 * - What a stream physically is, per backend, is `SPECS.md` §3: a socket for WebDAV, SFTP and SMB, a chunk-at-a-time
 *   transfer for filen and the vault, a whole block's worth for Proton Drive, and a disk passthrough for MEGA, whose
 *   source completes its download before it answers the first byte.
 */
interface Streaming {

    suspend fun openSource(path: String): ByteSource

    suspend fun openSink(path: String): ByteSink
}

/** The buffer size a stream is driven at: large enough to keep a transport busy, small enough to stay off the heap. */
const val STREAM_BUFFER_BYTES: Int = 64 * 1024

/**
 * Copies one open source into one open sink, a buffer at a time.
 *
 * It lives here, beside the two interfaces, because every caller that streams needs the same loop and none of them
 * should invent its own buffer size. [onBytes] is called with the running total after each buffer, which is what a
 * screen needs and what a hash does not: the digest is the caller's business, since only it knows which one.
 */
suspend fun copyStream(
    source: ByteSource,
    sink: ByteSink,
    bufferBytes: Int = STREAM_BUFFER_BYTES,
    onBytes: (total: Long) -> Unit = {},
) {
    require(bufferBytes > 0) { "a stream buffer has to hold at least one byte" }
    val buffer = ByteArray(bufferBytes)
    var total = 0L
    while (true) {
        val read = source.read(buffer, 0, buffer.size)
        if (read <= 0) break
        sink.write(buffer, 0, read)
        total += read
        onBytes(total)
    }
}

/**
 * Drains a whole source into memory.
 *
 * The fallback half of the contract: a caller that needs the bytes as a `ByteArray` — a provider's metadata digest, a
 * test, an engine meeting a backend that declines streaming — reads them through the same interface rather than a
 * second implementation. There is no guard against a source larger than the heap because the caller is the one choosing
 * to hold it.
 */
suspend fun ByteSource.readAll(bufferBytes: Int = STREAM_BUFFER_BYTES): ByteArray {
    val buffer = ByteArray(bufferBytes)
    var out = ByteArray(bufferBytes.coerceAtLeast(1024))
    var size = 0
    while (true) {
        val read = read(buffer, 0, buffer.size)
        if (read <= 0) break
        if (size + read > out.size) {
            val grown = ByteArray(maxOf(out.size * 2, size + read))
            out.copyInto(grown, 0, 0, size)
            out = grown
        }
        buffer.copyInto(out, size, 0, read)
        size += read
    }
    return out.copyOf(size)
}
