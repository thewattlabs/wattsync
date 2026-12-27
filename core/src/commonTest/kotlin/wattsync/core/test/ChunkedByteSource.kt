package wattsync.core.test

import wattsync.core.spi.ByteSource

/**
 * A source over a byte array that answers in [chunkSize] pieces, never the whole buffer at once.
 *
 * A transport delivers what it has, not what was asked for, and a streamed copy that assumed a full read would look
 * correct against a source that never gave a short one. This is the source that makes the short read happen.
 */
class ChunkedByteSource(
    private val bytes: ByteArray,
    private val chunkSize: Int,
) : ByteSource {

    private var offset = 0

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val remaining = bytes.size - this.offset
        if (remaining <= 0) return 0
        val take = minOf(length, minOf(chunkSize, remaining))
        bytes.copyInto(buffer, offset, this.offset, this.offset + take)
        this.offset += take
        return take
    }

    override suspend fun close() = Unit
}
