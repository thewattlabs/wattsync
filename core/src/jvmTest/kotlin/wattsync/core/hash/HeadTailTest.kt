package wattsync.core.hash

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The head and tail a streamed check keeps must be the head and tail a whole-file check would have sliced.
 *
 * If they differ, a streamed pass writes a digest record that a later sample check reports as changed — damage that
 * never happened, which is the worst kind of false positive an integrity check can produce.
 */
class HeadTailTest {

    private val sample = 8

    private fun accumulated(bytes: ByteArray, bufferBytes: Int = 5): HeadTail {
        val headTail = HeadTail(sample)
        var offset = 0
        while (offset < bytes.size) {
            val take = minOf(bufferBytes, bytes.size - offset)
            headTail.update(bytes, offset, take)
            offset += take
        }
        if (bytes.isEmpty()) headTail.update(bytes, 0, 0)
        return headTail
    }

    private fun expectedHead(bytes: ByteArray): ByteArray =
        if (bytes.size <= sample) bytes else bytes.copyOfRange(0, sample)

    private fun expectedTail(bytes: ByteArray): ByteArray =
        if (bytes.size <= sample) bytes else bytes.copyOfRange(bytes.size - sample, bytes.size)

    @Test
    fun sizesAroundTheSampleMatchTheSlicedFile() {
        for (size in listOf(0, 1, sample - 1, sample, sample + 1, sample * 3 + 2)) {
            val bytes = ByteArray(size) { index -> (index * 7 + 1).toByte() }
            val headTail = accumulated(bytes)

            assertContentEquals(expectedHead(bytes), headTail.headBytes(), "head of $size bytes")
            assertContentEquals(expectedTail(bytes), headTail.tailBytes(), "tail of $size bytes")
            assertEquals(size.toLong(), headTail.totalBytes)
        }
    }

    @Test
    fun aBufferLargerThanTheSampleKeepsTheLastSampleBytes() {
        val bytes = ByteArray(64) { index -> index.toByte() }

        val headTail = HeadTail(sample)
        headTail.update(bytes)

        assertContentEquals(bytes.copyOfRange(56, 64), headTail.tailBytes())
        assertContentEquals(bytes.copyOfRange(0, 8), headTail.headBytes())
    }

    @Test
    fun oneByteAtATimeIsTheSameAsOneBuffer() {
        val bytes = ByteArray(37) { index -> (255 - index).toByte() }

        val dribbled = accumulated(bytes, bufferBytes = 1)
        val atOnce = accumulated(bytes, bufferBytes = 37)

        assertContentEquals(atOnce.headBytes(), dribbled.headBytes())
        assertContentEquals(atOnce.tailBytes(), dribbled.tailBytes())
    }

    @Test
    fun anEmptyFileHasNoHeadAndNoTail() {
        val headTail = HeadTail(sample)
        headTail.update(ByteArray(0), 0, 0)

        assertEquals(0, headTail.headBytes().size)
        assertEquals(0, headTail.tailBytes().size)
        assertEquals(0L, headTail.totalBytes)
    }
}
