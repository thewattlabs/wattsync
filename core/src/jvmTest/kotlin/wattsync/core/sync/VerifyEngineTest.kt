package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.log.TransferDirection
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.model.EndpointRef
import wattsync.core.spi.Backend
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.ContentWitness
import wattsync.core.spi.FileEntry
import wattsync.core.spi.ProviderDigest
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.spi.Streaming
import wattsync.core.state.DigestManifestStore
import wattsync.core.state.DigestRecord
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.PairSide
import wattsync.core.test.FakeBackend

/**
 * The integrity check: what each depth finds, what it must never do, and the two answers that are not a difference.
 *
 * The engine's contract is narrow enough to state as tests — read, compare, report, and never write — and the ones
 * that matter most are the negative ones: a file it could not read is unknown and not missing, and a pass that
 * cannot list a side fails instead of reporting a clean result.
 */
class VerifyEngineTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System

    private fun pair(mode: SyncMode = SyncMode.BACKUP) = SyncPair(
        id = "pair-1",
        name = "Documents",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "target", SideEncryption.PLAIN),
        mode = mode,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        schedule = null,
        allowMassDeletion = true,
        createdAt = clock.now(),
    )

    private fun recordFor(bytes: ByteArray, mtime: Long? = 1_000L): DigestRecord =
        DigestRecords.of(hasher, bytes, hasher.sha256Hex(bytes), mtime, witnessKind = null, clock = clock)

    private fun engine(
        manifests: DigestManifestStore,
        log: InMemoryTransferLogStore = InMemoryTransferLogStore(),
    ) = VerifyEngine(hasher, manifests, log)

    @Test
    fun structureReportsEachKindOfDifferenceSeparately(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val intact = "intact".encodeToByteArray()
        val resized = "resized".encodeToByteArray()
        target.files["intact.txt"] = intact
        target.files["resized.txt"] = resized
        target.files["untracked.txt"] = "new".encodeToByteArray()
        target.mtimes["intact.txt"] = 1_000L
        manifests.record("pair-1", PairSide.TARGET, "intact.txt", recordFor(intact))
        manifests.record("pair-1", PairSide.TARGET, "resized.txt", recordFor("tiny".encodeToByteArray()))
        manifests.record("pair-1", PairSide.TARGET, "gone.txt", recordFor("gone".encodeToByteArray()))

        val summary = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.STRUCTURE)

        assertEquals(1, summary.matched, "the file that still matches")
        assertEquals(1, summary.sizeChanged, "the file that grew")
        assertEquals(1, summary.missing, "the record with no file behind it")
        assertEquals(1, summary.unrecorded, "the file no run ever wrote")
        assertEquals(0, summary.unknown, "nothing failed to read")
        assertEquals(0, summary.bytesRead, "a structure check reads no content")
        assertEquals(4, summary.examined)
    }

    @Test
    fun aFailedListingFailsThePassInsteadOfReportingNothing(): Unit = runBlocking {
        val target = FakeBackend()
        target.failListFor = ""
        try {
            engine(InMemoryDigestManifestStore()).run(pair(), FakeBackend(), target, IntegrityDepth.STRUCTURE)
            fail("a listing that failed must not become an empty report")
        } catch (e: DeletionSafetyException) {
            assertTrue(e.message!!.contains("scan was incomplete"), e.message)
        }
    }

    @Test
    fun aFileThatCannotBeReadIsUnknownAndNeverMissing(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val bytes = "content".encodeToByteArray()
        target.files["locked.txt"] = bytes
        target.failReadsFor = "locked.txt"
        manifests.record("pair-1", PairSide.TARGET, "locked.txt", recordFor(bytes))

        val summary = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)

        assertEquals(0, summary.missing, "a file that could not be read is not absent")
        assertEquals(1, summary.unknown, "it is unknown, and the report says so")
        assertEquals(0, summary.matched)
    }

    @Test
    fun aCheckNeverWritesMovesOrDeletes(): Unit = runBlocking {
        val inner = FakeBackend()
        val target = RecordingBackend(inner)
        val manifests = InMemoryDigestManifestStore()
        val bytes = "content".encodeToByteArray()
        inner.files["file.txt"] = bytes
        manifests.record("pair-1", PairSide.TARGET, "file.txt", recordFor(bytes))

        engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)

        assertEquals(0, target.writes, "a verify pass writes nothing")
        assertEquals(0, target.moves, "and moves nothing")
        assertEquals(0, target.deletes, "and deletes nothing")
        assertTrue(target.reads > 0, "it did read the file it checked")
    }

    @Test
    fun fullFindsDamageThatPreservedTheSize(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val original = "0123456789".encodeToByteArray()
        val rotted = "012345678X".encodeToByteArray()
        target.files["report.txt"] = rotted
        target.mtimes["report.txt"] = 1_000L
        manifests.record("pair-1", PairSide.TARGET, "report.txt", recordFor(original))

        val structure = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.STRUCTURE)
        val full = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)

        assertEquals(1, structure.matched, "size and time survive a single flipped byte, which is the point")
        assertEquals(1, full.mismatched, "every byte, hashed, is what finds it")
    }

    @Test
    fun sampleSeesTheEndsAndSaysNothingAboutTheMiddle(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val original = ByteArray(3 * VerifyEngine.SAMPLE_BYTES) { it.toByte() }
        val damagedMiddle = original.copyOf().also { it[VerifyEngine.SAMPLE_BYTES + 10] = 0x7F }
        target.files["big.bin"] = damagedMiddle
        manifests.record("pair-1", PairSide.TARGET, "big.bin", recordFor(original))

        val summary = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.SAMPLE)

        assertEquals(1, summary.matched, "damage in the middle passes a sample — a limit the sheet states")
        assertEquals(2L * VerifyEngine.SAMPLE_BYTES, summary.bytesRead, "and the cost is the estimate the sheet showed")
    }

    @Test
    fun sampleCatchesATruncatedFile(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val original = ByteArray(3 * VerifyEngine.SAMPLE_BYTES) { it.toByte() }
        target.files["cut.bin"] = original.copyOf(VerifyEngine.SAMPLE_BYTES + 100)
        manifests.record("pair-1", PairSide.TARGET, "cut.bin", recordFor(original))

        val summary = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.SAMPLE)

        assertEquals(1, summary.mismatched, "a file cut short fails on its tail")
    }

    @Test
    fun witnessComparesTheProvidersDigestWithoutReadingContent(): Unit = runBlocking {
        val inner = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val bytes = "content".encodeToByteArray()
        inner.files["file.txt"] = bytes
        val declared = hasher.blake3Hex(bytes)
        inner.files["file.txt"] = bytes
        manifests.record(
            "pair-1",
            PairSide.TARGET,
            "file.txt",
            recordFor(bytes).copy(blake3Hex = declared, providerDigest = declared, providerDigestKind = ProviderDigestKind.BLAKE3),
        )
        val target = WitnessingBackend(inner, ProviderDigest(ProviderDigestKind.BLAKE3, declared))

        val matched = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.WITNESS)

        assertEquals(1, matched.matched, "the provider still declares the digest this app recorded")
        assertEquals(0, matched.bytesRead, "and no content was read to learn it")
        assertTrue(target.reads == 0, "the witness answers from the listing, not from the file")

        val changed = WitnessingBackend(inner, ProviderDigest(ProviderDigestKind.BLAKE3, "0".repeat(64)))
        val summary = engine(manifests).run(pair(), FakeBackend(), changed, IntegrityDepth.WITNESS)
        assertEquals(1, summary.mismatched, "a different digest at the provider is the finding")
        assertEquals(0, summary.bytesRead)
    }

    @Test
    fun fullStopsAtItsBudgetAndResumesWhereItStopped(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        repeat(4) { index ->
            val bytes = ByteArray(1024) { index.toByte() }
            target.files["file$index.bin"] = bytes
            manifests.record("pair-1", PairSide.TARGET, "file$index.bin", recordFor(bytes))
        }

        val first = engine(manifests).run(
            pair(),
            FakeBackend(),
            target,
            IntegrityDepth.FULL,
            VerifyBudget(maxBytes = 1024),
        )

        assertFalse(first.finishedFully, "a budget stops the pass between files")
        assertEquals(1, first.matched, "and reports what it managed")
        val cursor = manifests.cursor("pair-1", PairSide.TARGET)
        assertNotNull(cursor, "the pass leaves a cursor so the next one continues")
        assertEquals("file0.bin", cursor.lastPath)

        val second = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)

        assertTrue(second.finishedFully, "the rest of the side is covered by the next pass")
        assertEquals(3, second.matched, "starting after the last path it checked")
        assertEquals(1, second.coveredBytesBefore / 1024)
        assertNull(manifests.cursor("pair-1", PairSide.TARGET), "a completed pass clears the cursor")
    }

    @Test
    fun anUnrecordedFileIsAdoptedOnlyByAFullPass(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        target.files["new.txt"] = "hello".encodeToByteArray()

        val structure = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.STRUCTURE)
        assertEquals(1, structure.unrecorded)
        assertEquals(0, structure.adopted, "structure learns nothing it could record")

        val full = engine(manifests).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)
        assertEquals(1, full.adopted, "a full pass measured the file, so it can record it")
        val adopted = manifests.allForPair("pair-1")[PairSide.TARGET]!!["new.txt"]!!
        assertEquals(hasher.sha256Hex("hello".encodeToByteArray()), adopted.sha256)
        assertFalse(adopted.crossChecked, "adopted is not cross-checked, and the record says so")
        assertNotNull(adopted.headSha256)
    }

    @Test
    fun aFileOfADifferentSizeIsAFindingAboutItsSizeRatherThanItsDigest(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val log = InMemoryTransferLogStore()
        target.files["file.txt"] = "damaged".encodeToByteArray()
        manifests.record("pair-1", PairSide.TARGET, "file.txt", recordFor("original".encodeToByteArray()))

        val summary = engine(manifests, log).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)

        assertEquals(1, summary.sizeChanged, "the size is what disagrees, and it is decided before a byte is read")
        val row = log.entriesForPair("pair-1").single { it.relativePath == "file.txt" }
        assertEquals(hasher.sha256Hex("original".encodeToByteArray()), row.expectedSha256, "the record's digest is named")
        assertTrue(
            row.errorMessage.orEmpty().contains("size is 7 bytes, recorded as 8"),
            "and so is both sizes: ${row.errorMessage}",
        )
    }

    @Test
    fun everyFindingIsALogRowWithBothDigests(): Unit = runBlocking {
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        val log = InMemoryTransferLogStore()
        target.files["file.txt"] = "damaged!".encodeToByteArray()
        manifests.record("pair-1", PairSide.TARGET, "file.txt", recordFor("original".encodeToByteArray()))

        engine(manifests, log).run(pair(), FakeBackend(), target, IntegrityDepth.FULL)

        val row = log.entriesForPair("pair-1").single { it.relativePath == "file.txt" }
        assertEquals(TransferDirection.VERIFY, row.direction)
        assertEquals(hasher.sha256Hex("original".encodeToByteArray()), row.expectedSha256)
        assertEquals(hasher.sha256Hex("damaged!".encodeToByteArray()), row.plaintextSha256)
        assertTrue(row.errorMessage!!.startsWith("target:"), "the row says which side it is about")
    }

    @Test
    fun aTwoWayPairChecksBothSides(): Unit = runBlocking {
        val source = FakeBackend()
        val target = FakeBackend()
        val manifests = InMemoryDigestManifestStore()
        source.files["s.txt"] = "s".encodeToByteArray()
        target.files["t.txt"] = "t".encodeToByteArray()
        manifests.record("pair-1", PairSide.SOURCE, "s.txt", recordFor("s".encodeToByteArray()))
        manifests.record("pair-1", PairSide.TARGET, "t.txt", recordFor("t".encodeToByteArray()))

        val summary = engine(manifests).run(pair(SyncMode.TWO_WAY), source, target, IntegrityDepth.STRUCTURE)

        assertEquals(2, summary.matched, "one file on each side, both recorded and both there")
    }
}

/** A backend that counts what a pass asked of it, so "reads and reports" can be asserted rather than promised. */
private class RecordingBackend(private val inner: FakeBackend) : Backend by inner {
    var writes = 0
    var moves = 0
    var deletes = 0
    var reads = 0

    override suspend fun read(path: String): ByteArray {
        reads++
        return inner.read(path)
    }

    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray? {
        val range = inner.readRange(path, offset, length) ?: return null
        reads++
        return range
    }

    /**
     * A streamed read counts as a read.
     *
     * The check no longer holds the file, so it reaches it through the stream; a counter that only saw `read` would
     * report that a full pass looked at nothing, which is the opposite of what happened.
     */
    override val streaming: Streaming = object : Streaming {
        override suspend fun openSource(path: String): ByteSource {
            reads++
            return inner.streaming!!.openSource(path)
        }

        override suspend fun openSink(path: String): ByteSink {
            writes++
            return inner.streaming!!.openSink(path)
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        writes++
        inner.write(path, content)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        moves++
        inner.move(sourcePath, targetPath)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        deletes++
        inner.delete(path, recursive)
    }
}

/** A backend that declares a digest, the way filen does, without touching the file to answer. */
private class WitnessingBackend(
    private val inner: FakeBackend,
    private val declared: ProviderDigest,
) : Backend by inner {

    var reads = 0

    override val contentWitness: ContentWitness = object : ContentWitness {
        override val kind: ProviderDigestKind = declared.kind
        override val contentDerived: Boolean = true
        override suspend fun digest(entry: FileEntry): ProviderDigest = declared
    }

    override suspend fun read(path: String): ByteArray {
        reads++
        return inner.read(path)
    }
}
