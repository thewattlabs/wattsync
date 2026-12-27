package wattsync.core.hash

/**
 * The first and last slice of a file, kept while the whole file goes past.
 *
 * A digest record stores `headSha256` and `tailSha256` over `SAMPLE_BYTES` at each end, because that is what makes a
 * sample check cheap: a reader compares two small reads instead of the file. A streamed check cannot slice a buffer it
 * no longer holds, so this keeps the head as it arrives and a ring of the tail, and hands both back at the end.
 *
 * It matches, byte for byte, what slicing the whole file would have produced: a file no longer than [sampleBytes] has
 * the same bytes at both ends, and everything else is the first and last [sampleBytes].
 */
class HeadTail(private val sampleBytes: Int = DEFAULT_SAMPLE_BYTES) {

    init {
        require(sampleBytes > 0) { "a head and tail sample has to hold at least one byte" }
    }

    private val head = ByteArray(sampleBytes)
    private var headSize = 0

    private val tail = ByteArray(sampleBytes)
    private var tailStart = 0
    private var tailSize = 0

    var totalBytes: Long = 0
        private set

    fun update(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size) {
        require(length >= 0 && offset >= 0 && offset + length <= buffer.size) { "range outside the buffer" }
        if (length == 0) return
        takeHead(buffer, offset, length)
        takeTail(buffer, offset, length)
        totalBytes += length
    }

    fun headBytes(): ByteArray = head.copyOf(headSize)

    /**
     * The last [sampleBytes] bytes, or the whole file when it was no longer than that.
     *
     * A short file is its own head and its own tail, which is why this answers with what the head kept rather than with
     * the ring: the ring would be the same bytes only by accident of ordering.
     */
    fun tailBytes(): ByteArray {
        if (totalBytes <= sampleBytes) return headBytes()
        val out = ByteArray(tailSize)
        val first = minOf(tailSize, tail.size - tailStart)
        tail.copyInto(out, 0, tailStart, tailStart + first)
        if (first < tailSize) tail.copyInto(out, first, 0, tailSize - first)
        return out
    }

    private fun takeHead(buffer: ByteArray, offset: Int, length: Int) {
        if (headSize == sampleBytes) return
        val take = minOf(length, sampleBytes - headSize)
        buffer.copyInto(head, headSize, offset, offset + take)
        headSize += take
    }

    private fun takeTail(buffer: ByteArray, offset: Int, length: Int) {
        if (length >= sampleBytes) {
            buffer.copyInto(tail, 0, offset + length - sampleBytes, offset + length)
            tailStart = 0
            tailSize = sampleBytes
            return
        }
        for (index in 0 until length) {
            tail[(tailStart + tailSize) % sampleBytes] = buffer[offset + index]
            if (tailSize < sampleBytes) {
                tailSize++
            } else {
                tailStart = (tailStart + 1) % sampleBytes
            }
        }
    }

    companion object {
        /** What the digest record samples at each end, which is the size a sample check compares. */
        const val DEFAULT_SAMPLE_BYTES: Int = 4096
    }
}
