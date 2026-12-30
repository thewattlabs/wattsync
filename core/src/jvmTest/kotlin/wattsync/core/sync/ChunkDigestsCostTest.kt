package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import wattsync.core.hash.DigestKind
import wattsync.core.hash.MessageDigestHasher

/**
 * What a digest per chunk costs on top of the whole-file digest a streamed copy already computes.
 *
 * The copy feeds the same buffers to two sinks: the SHA-256 the manifest records for the whole file, and the per-chunk
 * digests that let a later `FULL` pass resume. That is one more pass over the bytes through SHA-256 and nothing else —
 * no extra read, no buffer held, and the second hasher is finished and replaced at each boundary rather than kept alive.
 * `SPECS.md` §4 states the measured figure, and this test is where it comes from: it is a wall-clock comparison, so the
 * bound is loose and the number is printed rather than asserted exactly.
 */
class ChunkDigestsCostTest {

    private val hasher = MessageDigestHasher()

    @Test
    fun collectingAChunkDigestCostsAboutOneMorePassOverTheDigest() {
        val block = 64 * 1024
        val total = 64 * 1024 * 1024
        val payload = ByteArray(block) { (it % 251).toByte() }

        fun copy(chunked: Boolean) {
            val whole = hasher.incremental(DigestKind.SHA256)
            val chunks = if (chunked) ChunkDigests(hasher) else null
            var written = 0
            while (written < total) {
                whole.update(payload, 0, payload.size)
                chunks?.update(payload, 0, payload.size)
                written += payload.size
            }
            whole.finishHex()
            chunks?.finish()
        }

        fun millis(rounds: Int, work: () -> Unit): Long {
            var best = Long.MAX_VALUE
            repeat(rounds) {
                val started = System.nanoTime()
                work()
                best = minOf(best, System.nanoTime() - started)
            }
            return best
        }

        copy(chunked = true)

        val plain = millis(3) { copy(chunked = false) }
        val chunked = millis(3) { copy(chunked = true) }
        val ratio = chunked.toDouble() / plain.toDouble()
        println("chunk digests: ${plain / 1_000_000} ms whole file, ${chunked / 1_000_000} ms with chunks, " +
            "${"%.2f".format(ratio)}x over 64 MiB")

        assertTrue(
            ratio <= 3.0,
            "a digest per chunk should cost about one more pass, not $ratio times one: $plain ms became $chunked ms",
        )
        val digests = ChunkDigests(hasher).also { it.update(payload, 0, payload.size) }.finish()
        assertEquals(1, digests.size, "a buffer smaller than a chunk is one unfinished chunk, not none")
        assertEquals(hasher.sha256Hex(payload), digests.single(), "a chunk's digest is the digest of its bytes")
    }
}
