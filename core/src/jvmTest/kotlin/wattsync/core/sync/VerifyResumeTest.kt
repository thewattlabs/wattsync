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
import wattsync.core.state.FileDigestManifestStore
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.PairSide
import wattsync.core.test.FakeBackend

/**
 * What a `FULL` pass that the budget interrupted does next when the record gives it nothing to continue from.
 *
 * A record written before chunk digests existed carries no boundary a pass could resume at, so the offset in the cursor
 * only says where the budget ran out: the next pass reads that file from the beginning, finishes it whatever the budget
 * says, and says in the log that it restarted. These tests pin both halves — the offset written when a pass stops
 * mid-file, and the restart that follows it, including the file that changed while nobody was looking. What a record
 * that *does* carry chunk digests does instead is `VerifyChunkedTest`.
 */
class VerifyResumeTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System

    private val pair = SyncPair(
        id = "pair-1",
        name = "resume",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = clock.now(),
    )

    private fun recordFor(bytes: ByteArray, mtime: Long? = 1_000L) =
        DigestRecords.of(hasher, bytes, hasher.sha256Hex(bytes), mtime, witnessKind = null, clock = clock)

    /** The same record as one written before chunk digests existed: no boundary to resume at, so a restart. */
    private fun wholeFileRecordFor(bytes: ByteArray, mtime: Long? = 1_000L) =
        recordFor(bytes, mtime).copy(chunkBytes = null, chunkSha256 = null)

    /** Two mebibytes, so a one-mebibyte budget has to stop in the middle of it. */
    private fun bigFile(): ByteArray = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }

    private fun engine(manifests: InMemoryDigestManifestStore, log: InMemoryTransferLogStore = InMemoryTransferLogStore()) =
        VerifyEngine(hasher, manifests, log)

    @Test
    fun aPassThatStopsInsideAFileWritesTheOffsetAndTheNextPassRestartsIt() = runBlocking {
        val bytes = bigFile()
        val target = FakeBackend()
        target.files["big.bin"] = bytes
        target.mtimes["big.bin"] = 1_000L
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", wholeFileRecordFor(bytes))
        val log = InMemoryTransferLogStore()

        val first = engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL, VerifyBudget(maxBytes = 1024L * 1024))

        assertEquals(0, first.examined, "half a file is not a verdict, so nothing was examined")
        assertEquals(0, first.matched)
        val cursor = assertNotNull(manifests.cursor(pair.id, PairSide.TARGET), "the pass stopped, so it left a cursor")
        assertEquals("big.bin", cursor.lastPath)
        assertTrue(cursor.byteOffset > 0, "the offset says where inside the file the budget ran out")
        assertTrue(
            cursor.byteOffset < bytes.size.toLong(),
            "a stop inside the file is the whole point: ${cursor.byteOffset} of ${bytes.size}",
        )
        val stopped = log.entriesForPair(pair.id).single { it.direction == TransferDirection.VERIFY }
        assertEquals(TransferResult.PARTIAL, stopped.result)
        assertTrue(
            stopped.errorMessage.orEmpty().contains("stopped after"),
            "the row says what happened: ${stopped.errorMessage}",
        )

        val second = engine(manifests, log).run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(1, second.matched, "the second pass finished the file and it matched")
        assertEquals(bytes.size.toLong(), second.bytesRead, "and it read the whole file, because a hash has no half")
        assertEquals(0, second.coveredBytesBefore, "the bytes of a file that was not finished are not credited as covered")
        val rows = log.entriesForPair(pair.id).map { it.direction to it.errorMessage }
        assertTrue(
            rows.any { (_, message) -> message.orEmpty().contains("restarted from the beginning") },
            "the restart is stated rather than silent: $rows",
        )
        assertNull(manifests.cursor(pair.id, PairSide.TARGET), "a finished pass leaves no cursor behind")
    }

    @Test
    fun aFileThatChangedBetweenPassesRestartsAndIsCountedOnce() = runBlocking {
        val bytes = bigFile()
        val target = FakeBackend()
        target.files["big.bin"] = bytes
        target.mtimes["big.bin"] = 1_000L
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "big.bin", wholeFileRecordFor(bytes))
        val log = InMemoryTransferLogStore()

        engine(manifests, log)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL, VerifyBudget(maxBytes = 1024L * 1024))

        val rewritten = ByteArray(bytes.size) { 0x5A }
        target.files["big.bin"] = rewritten
        target.mtimes["big.bin"] = 9_000L
        val second = engine(manifests, log).run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL)

        assertEquals(1, second.examined, "the file is examined once, not once per pass")
        assertEquals(1, second.mismatched, "the resumed read hashes the version that is there now, and it differs")
        assertEquals(0, second.matched)
        assertEquals(rewritten.size.toLong(), second.bytesRead)
    }

    @Test
    fun aBudgetExhaustedBetweenFilesLeavesAnOffsetOfZero() = runBlocking {
        val bytes = ByteArray(1024) { (it % 97).toByte() }
        val target = FakeBackend()
        target.files["a.bin"] = bytes
        target.files["b.bin"] = bytes
        target.mtimes["a.bin"] = 1_000L
        target.mtimes["b.bin"] = 1_000L
        val manifests = InMemoryDigestManifestStore()
        manifests.record(pair.id, PairSide.TARGET, "a.bin", recordFor(bytes))
        manifests.record(pair.id, PairSide.TARGET, "b.bin", recordFor(bytes))

        val first = engine(manifests)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL, VerifyBudget(maxBytes = 1024, maxMillis = null))

        val cursor = assertNotNull(manifests.cursor(pair.id, PairSide.TARGET))
        assertEquals("a.bin", cursor.lastPath)
        assertEquals(0L, cursor.byteOffset, "a pass that finished its file stops before the next one, not inside it")
        assertEquals(1, first.matched)
    }

    @Test
    fun aBudgetThatStopsBeforeAnyByteWritesNoCursorAtAll() = runBlocking {
        val bytes = ByteArray(1024) { 7 }
        val target = FakeBackend()
        target.files["a.bin"] = bytes
        target.mtimes["a.bin"] = 1_000L
        val manifests = InMemoryDigestManifestStore()

        val summary = engine(manifests)
            .run(pair, FakeBackend(exposesFeed = false), target, IntegrityDepth.FULL, VerifyBudget(maxBytes = 0))

        assertEquals(0, summary.examined)
        assertNull(
            manifests.cursor(pair.id, PairSide.TARGET),
            "nothing was read, so there is no file to resume and no cursor to explain it with",
        )
    }

    @Test
    fun aCursorWrittenBeforeTheOffsetColumnReadsAsZero() = runBlocking {
        val dir = Files.createTempDirectory("wattsync-cursor").toFile()
        try {
            val file = File(dir, "manifest.json")
            file.writeText(
                """{"pairs":{},"cursors":{"pair-1":{"TARGET":{"side":"target","lastPath":"big.bin",""" +
                    """"coveredBytes":4096,"totalBytes":1048576,"startedAtEpochMillis":1700000000000}}}}""",
            )

            val cursor = assertNotNull(FileDigestManifestStore(file).cursor("pair-1", PairSide.TARGET))

            assertEquals("big.bin", cursor.lastPath)
            assertEquals(4096L, cursor.coveredBytes)
            assertEquals(0L, cursor.byteOffset, "a cursor from before the column means \"was not inside a file\"")
        } finally {
            dir.deleteRecursively()
        }
    }
}
