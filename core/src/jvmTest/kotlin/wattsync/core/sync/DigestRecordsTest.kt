package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher

/**
 * What a record says after a run writes it back without reading the file again.
 *
 * The pre-filter and the two-way scan both rewrite a path's record from what they already know. The rule these cases pin
 * is that a rewrite may not *weaken* the record: the digests a copy collected stay, and the absence of a digest a scan
 * could not produce stays an absence instead of becoming a value that can never match.
 */
class DigestRecordsTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System

    @Test
    fun aScanOnlyRecordRewrittenByASkipStaysScanOnly() {
        val bytes = "hello".encodeToByteArray()
        val scanOnly = DigestRecords.fromState(hasher.sha256Hex(bytes), bytes.size.toLong(), 1_000L, clock)

        val rewritten = DigestRecords.of(DigestRecords.digestOf(scanOnly), 1_000L, clock)

        assertNull(rewritten.headSha256, "a scan knows no head, and a rewrite must not invent one")
        assertNull(rewritten.tailSha256)
        assertNull(rewritten.chunkBytes, "and no chunk size, because it has no chunk digests to go with it")
        assertNull(rewritten.chunkSha256)
        assertNull(rewritten.chunkPlan())
    }

    @Test
    fun aRecordWithChunkDigestsKeepsThemAndTheSizeTheyCover() {
        val bytes = ByteArray(VerifyEngine.CHUNK_BYTES + 17) { (it % 251).toByte() }
        val full = DigestRecords.of(hasher, bytes, hasher.sha256Hex(bytes), 1_000L, witnessKind = null, clock = clock)
        assertEquals(2, full.chunkSha256?.size)

        val rewritten = DigestRecords.of(DigestRecords.digestOf(full), 1_000L, clock)

        assertEquals(full.chunkSha256, rewritten.chunkSha256, "the digests the copy collected are not thrown away")
        assertEquals(full.chunkBytes, rewritten.chunkBytes)
        assertNotNull(rewritten.chunkPlan(), "so a check can still resume against them")
        assertEquals(full.headSha256, rewritten.headSha256, "and the sample check still has its two slices")
        assertEquals(full.tailSha256, rewritten.tailSha256)
    }

    @Test
    fun anEmptyFileIsTheOneRecordThatCarriesAChunkSizeWithNoChunks() {
        val empty = ByteArray(0)
        val record = DigestRecords.of(hasher, empty, hasher.sha256Hex(empty), 1_000L, witnessKind = null, clock = clock)

        assertEquals(emptyList(), record.chunkSha256)
        assertEquals(VerifyEngine.CHUNK_BYTES.toLong(), record.chunkBytes)
        val plan = assertNotNull(record.chunkPlan(), "an empty file has no chunks and is still fully described")
        assertEquals(0, plan.count)
    }

    @Test
    fun aChunkSizeWithoutDigestsIsNeverWritten() {
        val bytes = ByteArray(VerifyEngine.CHUNK_BYTES + 1)
        val full = DigestRecords.of(hasher, bytes, hasher.sha256Hex(bytes), 1_000L, witnessKind = null, clock = clock)
        val stripped = DigestRecords.of(
            DigestRecords.digestOf(full).copy(chunkSha256 = emptyList(), chunkBytes = VerifyEngine.CHUNK_BYTES.toLong()),
            1_000L,
            clock,
        )

        assertNull(stripped.chunkBytes, "a size with no digests is a record a check has to ignore, so it is not written")
        assertNull(stripped.chunkSha256)
    }
}
