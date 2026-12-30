package wattsync.core.sync

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferResult
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.Backend
import wattsync.core.spi.FileEntry
import wattsync.core.state.FileDigestManifestStore
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.PairSide
import wattsync.core.test.FakeBackend

/**
 * A `FULL` pass resumed at a chunk boundary, measured by what it asked the backend to read.
 *
 * A whole-file digest cannot be continued, so #246 could only bound a pass and pay one extra read of the file that
 * straddled the budget. A record that carries chunk digests is different: every chunk before the boundary was compared
 * when it was written, so a resumed pass reads the rest and nothing before it. These tests pin that against the ranges
 * the backend was asked for — not against a timing, which would say nothing about which bytes moved.
 */
class VerifyChunkedTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System

    private val chunkBytes: Int = VerifyEngine.CHUNK_BYTES
    private val chunk = chunkBytes.toLong()

    private val pair = SyncPair(
        id = "pair-1",
        name = "chunked",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = clock.now(),
    )

    /** Twenty mebibytes: five chunks of [VerifyEngine.CHUNK_BYTES], so a six-mebibyte budget stops inside the file. */
    private fun twentyMebibytes(): ByteArray = ByteArray(20 * 1024 * 1024) { (it % 251).toByte() }

    private fun engine(manifests: InMemoryDigestManifestStore, log: InMemoryTransferLogStore) =
        VerifyEngine(hasher, manifests, log)

    private fun recordFor(bytes: ByteArray) =
        DigestRecords.of(hasher, bytes, hasher.sha256Hex(bytes), 1_000L, witnessKind = null, clock = clock)

    private fun backendWith(bytes: ByteArray) = FakeBackend(exposesFeed = false).apply {
        files["big.bin"] = bytes
        mtimes["big.bin"] = 1_000L
    }

    @Test
    fun aPassThatStopsAtAChunkBoundaryResumesThereAndReadsOnlyTheRest() = runBlocking {
        val bytes = twentyMebibytes()
        val target = backendWith(bytes)
        val manifests = InMemoryDigestManifestStore()
        val record = recordFor(bytes)
        assertEquals(5, record.chunkSha256?.size, "twenty mebibytes is five chunks of four")
        manifests.record(pair.id, PairSide.TARGET, "big.bin", record)
        val log = InMemoryTransferLogStore()

        val first = engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL, VerifyBudget(maxBytes = 6L * 1024 * 1024))

        assertEquals(0, first.examined, "a file the budget stopped inside has no verdict")
        assertEquals(
            listOf(0L to chunkBytes, chunk to chunkBytes),
            target.rangeRequests,
            "the pass read two chunks and stopped at the boundary after the second: " +
                "one more would have made it longer than its budget",
        )
        val cursor = assertNotNull(manifests.cursor(pair.id, PairSide.TARGET), "the pass stopped, so it left a cursor")
        assertEquals("big.bin", cursor.lastPath)
        assertEquals(2 * chunk, cursor.byteOffset, "the offset is a chunk boundary, which is the only place a pass can stop")
        assertEquals(
            2 * chunk,
            cursor.coveredBytes,
            "bytes before the boundary were compared, so they are covered rather than work the next pass repeats",
        )
        val stopped = log.entriesForPair(pair.id).single { it.direction == TransferDirection.VERIFY }
        assertEquals(TransferResult.PARTIAL, stopped.result)
        assertTrue(
            "at a chunk boundary" in stopped.errorMessage.orEmpty(),
            "the row says where it stopped and why that is the right place: ${stopped.errorMessage}",
        )

        target.rangeRequests.clear()
        val second = engine(manifests, log).run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(
            listOf(2 * chunk to chunkBytes, 3 * chunk to chunkBytes, 4 * chunk to chunkBytes),
            target.rangeRequests,
            "the resumed pass reads only the chunks after the boundary, and never the three it skipped",
        )
        assertEquals(1, second.matched, "the file matched")
        assertEquals(1, second.chunkedChecks, "and it was compared chunk by chunk")
        assertEquals(0, second.wholeFileChecks)
        assertEquals(3 * chunk, second.bytesRead, "three chunks, not the whole twenty mebibytes")
        assertEquals(2 * chunk, second.coveredBytesBefore, "the two chunks the first pass proved are carried over")
        assertEquals(5 * chunk, second.coveredBytesBefore + second.bytesRead, "together they cover the file")
        assertNull(manifests.cursor(pair.id, PairSide.TARGET), "a finished pass leaves no cursor behind")
        assertEquals(
            TransferResult.SUCCESS,
            log.entriesForPair(pair.id).last { it.direction == TransferDirection.VERIFY }.result,
        )
    }

    @Test
    fun aFileThatChangedFailsAtTheFirstChunkThatDiffersAndSaysWhichOne() = runBlocking {
        val bytes = twentyMebibytes()
        val target = backendWith(bytes)
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", recordFor(bytes))
        val log = InMemoryTransferLogStore()

        bytes[2 * VerifyEngine.CHUNK_BYTES + 17] = (bytes[2 * VerifyEngine.CHUNK_BYTES + 17] + 1).toByte()
        target.files["big.bin"] = bytes

        val summary = engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(1, summary.mismatched)
        assertEquals(0, summary.matched)
        val failed = log.entriesForPair(pair.id).single { it.result == TransferResult.FAILED }
        assertTrue(
            "chunk 2 of 5" in failed.errorMessage.orEmpty(),
            "the row names the chunk a reader has to look at: ${failed.errorMessage}",
        )
        assertEquals(
            listOf(0L to chunkBytes, chunk to chunkBytes, 2 * chunk to chunkBytes),
            target.rangeRequests,
            "the two chunks before the damaged one matched, so the third is where it stops",
        )
    }

    @Test
    fun aRecordWithoutChunkDigestsIsReadWholeAndThePassSaysSo() = runBlocking {
        val bytes = twentyMebibytes()
        val target = backendWith(bytes)
        val manifests = InMemoryDigestManifestStore()
        manifests.record(
            pair.id,
            PairSide.TARGET,
            "big.bin",
            recordFor(bytes).copy(chunkBytes = null, chunkSha256 = null),
        )

        val summary = engine(manifests, InMemoryTransferLogStore())
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(1, summary.matched)
        assertEquals(0, summary.chunkedChecks, "there is nothing to compare chunk by chunk")
        assertEquals(1, summary.wholeFileChecks)
        assertTrue(
            summary.describe().contains("1 whole"),
            "the report says which way the file was compared: ${summary.describe()}",
        )
        assertTrue(
            target.rangeRequests.isEmpty(),
            "a whole-file check streams the file rather than asking for pieces: ${target.rangeRequests}",
        )
    }

    @Test
    fun aChunkedRecordOnABackendThatCannotReadARangeIsReadWholeAndSaysWhy() = runBlocking {
        val bytes = twentyMebibytes()
        val inner = backendWith(bytes)
        val noRanges = object : wattsync.core.spi.Backend by inner {
            override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray? = null
        }
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", recordFor(bytes))
        val log = InMemoryTransferLogStore()

        val first = engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), noRanges, IntegrityDepth.FULL, VerifyBudget(maxBytes = 6L * 1024 * 1024))
        val cursor = assertNotNull(manifests.cursor(pair.id, PairSide.TARGET), "the first pass stopped inside the file")
        assertTrue(cursor.byteOffset > 0, "the budget ran out mid-file: ${cursor.byteOffset}")
        assertEquals(
            0L,
            cursor.coveredBytes,
            "no chunk was proven, so none of the bytes read count as covered and the next pass reads them again",
        )
        assertEquals(0, first.matched)

        val second = engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), noRanges, IntegrityDepth.FULL)

        assertEquals(1, second.matched)
        assertEquals(0, second.chunkedChecks, "the backend cannot read a range, so nothing was compared chunk by chunk")
        assertEquals(1, second.wholeFileChecks)
        assertTrue(
            log.entriesForPair(pair.id).any { row ->
                row.errorMessage.orEmpty().contains("cannot read a range")
            },
            "the restart says why it is a restart: ${log.entriesForPair(pair.id).map { it.errorMessage }}",
        )
    }

    @Test
    fun anAdoptedFileIsRecordedWithChunkDigestsSoTheNextPassCanResume() = runBlocking {
        val bytes = ByteArray(9 * 1024 * 1024) { (it % 97).toByte() }
        val target = backendWith(bytes)
        val manifests = InMemoryDigestManifestStore()

        engine(manifests, InMemoryTransferLogStore())
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        val adopted = assertNotNull(manifests.allForPair(pair.id)[PairSide.TARGET]?.get("big.bin"))
        assertEquals(VerifyEngine.CHUNK_BYTES.toLong(), adopted.chunkBytes)
        assertEquals(
            3,
            adopted.chunkSha256?.size,
            "nine mebibytes is two full chunks and a short one, and the short one is recorded too",
        )
        assertEquals(adopted.chunkSha256, recordFor(bytes).chunkSha256)
    }

    @Test
    fun aRecordWrittenBeforeChunkDigestsDecodesWithNoneAndIsWrittenBackWithThem(): Unit = runBlocking {
        val dir = Files.createTempDirectory("wattsync-manifest").toFile()
        try {
            val file = File(dir, "manifest.json")
            val sha = hasher.sha256Hex("original".encodeToByteArray())
            file.writeText(
                """{"pairs":{"pair-1":{"TARGET":{"file.txt":{"sha256":"$sha","sizeBytes":8,""" +
                    """"modifiedAtEpochMillis":1000,"recordedAtEpochMillis":1700000000000}}}}}""",
            )

            val before = assertNotNull(FileDigestManifestStore(file).allForPair("pair-1")[PairSide.TARGET]?.get("file.txt"))
            assertEquals(sha, before.sha256, "every other field still decodes")
            assertNull(before.chunkBytes, "a manifest from before the column has no chunk size")
            assertNull(before.chunkSha256, "and no chunk digests")
            assertNull(before.chunkPlan(), "so there is no boundary to resume at, and the check reads the file whole")

            val bytes = ByteArray(9 * 1024 * 1024) { (it % 97).toByte() }
            FileDigestManifestStore(file).record("pair-1", PairSide.TARGET, "big.bin", recordFor(bytes))

            val after = assertNotNull(FileDigestManifestStore(file).allForPair("pair-1")[PairSide.TARGET]?.get("big.bin"))
            assertEquals(VerifyEngine.CHUNK_BYTES.toLong(), after.chunkBytes)
            assertEquals(3, after.chunkSha256?.size, "a record written now survives the round trip with its chunks")
            assertNotNull(after.chunkPlan())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aFileThatGrewSinceItWasRecordedFailsAtTheSizeTheRecordNames() = runBlocking {
        val recorded = twentyMebibytes()
        val target = backendWith(recorded + byteArrayOf(7))
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", recordFor(recorded))
        val log = InMemoryTransferLogStore()

        val summary = engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(1, summary.sizeChanged, "a file longer than its record has not matched it")
        assertEquals(0, summary.matched)
        assertEquals(emptyList(), target.rangeRequests, "and it was not compared chunk by chunk at all")
        val row = log.entriesForPair(pair.id).single { it.direction == TransferDirection.VERIFY }
        assertEquals(TransferResult.FAILED, row.result)
        assertTrue(
            row.errorMessage.orEmpty().contains("size is ${recorded.size + 1} bytes, recorded as ${recorded.size}"),
            "the row names both sizes: ${row.errorMessage}",
        )
    }

    @Test
    fun aFileThatGrewIsCaughtEvenWhenTheListingNamesNoSize() = runBlocking {
        val recorded = twentyMebibytes()
        val inner = backendWith(recorded + "one byte more".encodeToByteArray())
        val sizeless = object : Backend by inner {
            override suspend fun list(path: String): List<FileEntry> =
                inner.list(path).map { entry -> entry.copy(sizeBytes = null) }
        }
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", recordFor(recorded))
        val log = InMemoryTransferLogStore()

        val summary = engine(manifests, log).run(pair, FakeBackend(exposesFeed = false), sizeless, IntegrityDepth.FULL)

        assertEquals(1, summary.mismatched, "the record's own size is the only bound such a listing leaves")
        assertEquals(
            recorded.size.toLong() to 1,
            inner.rangeRequests.last(),
            "one byte past the record is what settles it, and only after every recorded chunk matched",
        )
        val row = log.entriesForPair(pair.id).single { it.direction == TransferDirection.VERIFY }
        assertTrue(
            "longer than the ${recorded.size} bytes recorded" in row.errorMessage.orEmpty(),
            "the row says the file is longer than the record: ${row.errorMessage}",
        )
    }

    @Test
    fun aFileOfTheRecordedLengthIsNotAskedForABytePastItsEndWhenTheListingAgrees() = runBlocking {
        val bytes = twentyMebibytes()
        val target = backendWith(bytes)
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", recordFor(bytes))

        val summary = engine(manifests, InMemoryTransferLogStore())
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(1, summary.matched)
        assertEquals(
            listOf(0L to chunkBytes, chunk to chunkBytes, 2 * chunk to chunkBytes, 3 * chunk to chunkBytes, 4 * chunk to chunkBytes),
            target.rangeRequests,
            "a listing that states the size costs the chunks and nothing more: no probe past the end",
        )
    }
}
