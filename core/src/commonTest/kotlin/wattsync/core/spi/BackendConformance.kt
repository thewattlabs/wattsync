package wattsync.core.spi

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The [`Backend`] contract, asserted once and run against every implementation.
 *
 * Each existing backend test already pinned one or two of these properties by hand
 * (`FilenBackendTest` and `SftpBackendTest` assert that deleting an absent path is a no-op and that
 * deleting a populated folder without `recursive` fails). This suite is where those expectations
 * live together, so a new backend is measured against all of them instead of against whichever
 * ones its author happened to think about.
 *
 * A subclass supplies one backend and leaves the paths to the suite, which uses a distinct name per
 * test so a shared instance cannot leak state between them.
 */
abstract class BackendConformance {

    protected abstract val backend: Backend

    /**
     * Puts [path] into a state where listing it must fail for a reason other than "not found", and
     * returns `true`. Returns `false` when this backend cannot be driven into that state on this
     * platform.
     *
     * The default refuses, so a subclass has to say which of the two it is: a silent `false` would
     * turn the distinction this suite exists to pin into an untested claim.
     */
    private companion object {
        const val FEED_FILE = "feed-created.txt"
        const val FEED_MOVED = "feed-moved.txt"
    }

    protected open suspend fun denyListing(path: String): Boolean =
        throw BackendException(
            "${this::class.simpleName ?: "the conformance subclass"} must supply a denied-listing case " +
                "(denyListing) or state why it cannot",
        )

    @Test
    fun writeIsReadableAndMetadataAgrees() = runTest {
        val content = "hello".encodeToByteArray()

        backend.write("roundtrip.txt", content)

        assertContentEquals(content, backend.read("roundtrip.txt"))
        val metadata = backend.metadata("roundtrip.txt")
        assertEquals(content.size.toLong(), metadata.sizeBytes)
        assertFalse(metadata.isDirectory)
    }

    @Test
    fun emptyFileRoundtrips() = runTest {
        backend.write("empty.bin", ByteArray(0))

        assertContentEquals(ByteArray(0), backend.read("empty.bin"))
        assertEquals(0L, backend.metadata("empty.bin").sizeBytes)
    }

    /**
     * The smallest file there is, written and read back.
     *
     * One byte is the case every "empty is special" branch gets wrong in the other direction: an empty file is no blocks
     * at all, and a backend that reused that branch for a length of one would answer nothing. The size it reports has to
     * be the one byte too, because a length is what a comparison decides with.
     */
    @Test
    fun aOneByteFileRoundtrips() = runTest {
        val content = byteArrayOf(7)

        backend.write("one-byte.bin", content)

        assertContentEquals(content, backend.read("one-byte.bin"))
        assertEquals(1L, backend.metadata("one-byte.bin").sizeBytes)
    }

    @Test
    fun listReturnsTheWholeTreeWithRelativePaths() = runTest {
        backend.write("tree/a.txt", byteArrayOf(1))
        backend.write("tree/sub/b.txt", byteArrayOf(2))
        backend.createDirectory("tree/sub/deep")
        backend.write("tree/sub/deep/c.txt", byteArrayOf(3))

        val entries = backend.list("")
        val paths = entries.map { it.path }.toSet()

        assertEquals(
            setOf(
                "tree",
                "tree/a.txt",
                "tree/sub",
                "tree/sub/b.txt",
                "tree/sub/deep",
                "tree/sub/deep/c.txt",
            ),
            paths,
            "list(\"\") must return the whole tree, not just the first level",
        )
        assertTrue(entries.first { it.path == "tree/sub" }.isDirectory)
        assertFalse(entries.first { it.path == "tree/a.txt" }.isDirectory)
        assertTrue(paths.none { it.startsWith("/") }, "paths must be relative: $paths")
    }

    @Test
    fun listOfMissingPathThrowsNotFound() = runTest {
        assertFailsWith<NotFoundException>("an unreadable path must not look like an empty folder") {
            backend.list("absent-directory")
        }
    }

    @Test
    fun listingADeniedPathThrowsInsteadOfReturningEmpty() = runTest {
        backend.createDirectory("denied-directory")
        backend.write("denied-directory/hidden.txt", byteArrayOf(1))
        backend.write("denied-sibling.txt", byteArrayOf(2))
        if (denyListing("denied-directory")) {
            val failure = assertFailsWith<BackendException> { backend.list("denied-directory") }

            assertFalse(
                failure is NotFoundException,
                "a path that exists but cannot be read is unknown, not absent: ${failure.message}",
            )
            assertTrue(
                backend.exists("denied-sibling.txt"),
                "the refused listing must not have changed anything",
            )
        }
    }

    @Test
    fun listOfAFileThrows() = runTest {
        backend.write("not-a-directory.txt", byteArrayOf(1))

        assertFailsWith<BackendException> { backend.list("not-a-directory.txt") }
    }

    @Test
    fun absentPathsAreNotFoundAndNotNull() = runTest {
        assertFailsWith<NotFoundException> { backend.metadata("absent.txt") }
        assertFalse(backend.exists("absent.txt"))
        assertNull(backend.metadataOrNull("absent.txt"))
    }

    @Test
    fun readOfADirectoryThrows() = runTest {
        backend.createDirectory("only-a-directory")

        assertFailsWith<BackendException> { backend.read("only-a-directory") }
    }

    @Test
    fun moveKeepsContentAndRemovesTheSource() = runTest {
        backend.write("move-source.txt", "content".encodeToByteArray())

        backend.move("move-source.txt", "move-target.txt")

        assertContentEquals("content".encodeToByteArray(), backend.read("move-target.txt"))
        assertFalse(backend.exists("move-source.txt"))
    }

    @Test
    fun moveOfMissingSourceThrowsNotFound() = runTest {
        assertFailsWith<NotFoundException> { backend.move("no-such-source.txt", "target.txt") }
    }

    @Test
    fun deleteOfAbsentPathDoesNotThrow() = runTest {
        backend.delete("already-gone.txt", recursive = false)
        backend.delete("already-gone-directory", recursive = true)
    }

    @Test
    fun deleteOfNonEmptyDirectoryRequiresRecursive() = runTest {
        backend.write("full-directory/file.txt", byteArrayOf(1))

        assertFailsWith<BackendException> { backend.delete("full-directory", recursive = false) }
        assertTrue(backend.exists("full-directory/file.txt"), "the refused delete must not remove anything")

        backend.delete("full-directory", recursive = true)
        assertFalse(backend.exists("full-directory/file.txt"))
    }

    @Test
    fun writeOverAnExistingPathReplacesIt() = runTest {
        backend.write("overwritten.txt", "old".encodeToByteArray())

        backend.write("overwritten.txt", "new".encodeToByteArray())

        assertContentEquals("new".encodeToByteArray(), backend.read("overwritten.txt"))
        assertEquals(
            listOf("overwritten.txt"),
            backend.list("").map { it.path }.filter { it == "overwritten.txt" },
            "a second write must replace the file, not add a second one beside it",
        )
        assertEquals(3L, backend.metadata("overwritten.txt").sizeBytes)
    }

    @Test
    fun writeReplacingLeavesNoStagingArtifact() = runTest {
        backend.write("replaced.txt", "old".encodeToByteArray())

        backend.writeReplacing("replaced.txt", "new".encodeToByteArray())

        assertContentEquals("new".encodeToByteArray(), backend.read("replaced.txt"))
        assertNoLeftoverStagingFiles()
    }

    @Test
    fun moveParkingExistingReplacesTargetAndLeavesNoParkedCopy() = runTest {
        backend.write("parking-source.txt", "new".encodeToByteArray())
        backend.write("parking-target.txt", "old".encodeToByteArray())

        backend.moveParkingExisting("parking-source.txt", "parking-target.txt")

        assertContentEquals("new".encodeToByteArray(), backend.read("parking-target.txt"))
        assertFalse(backend.exists("parking-source.txt"))
        assertNoLeftoverStagingFiles()
    }

    /**
     * The change feed, when the backend has one.
     *
     * Every assertion below is skipped for a backend that answers `null` from [Backend.changeFeed], and that
     * is deliberate: a directory has nothing better than a scan. What the suite refuses to allow is a *feed*
     * that behaves differently from the contract — one whose cursor is not accepted back, whose replay is
     * not idempotent, or that misses a write, an update, a move or a deletion.
     *
     * They are `open` because a backend can have a feed this suite cannot drive *here* while measuring it
     * elsewhere: a subclass then overrides them with a skip that names the reason and what does measure it, rather
     * than reporting a pass the suite never reached.
     */
    @Test
    open fun theCursorTheFeedIssuesIsOneItAcceptsBack() = runTest {
        val feed = backend.changeFeed ?: return@runTest

        val page = feed.changes(feed.latestCursor())

        assertEquals(page, feed.changes(feed.latestCursor()), "replaying a cursor has to answer the same page")
        assertEquals(
            page.cursor,
            feed.changes(page.cursor).cursor,
            "the cursor a page carries has to be one the feed accepts back",
        )
        assertTrue(page.cursor.isNotEmpty(), "a page carried an empty cursor")
    }

    @Test
    open fun aWriteAndAnUpdateAreReportedInTheFeed() = runTest {
        val feed = backend.changeFeed ?: return@runTest
        val beforeCreate = feed.latestCursor()

        backend.write(FEED_FILE, "one".encodeToByteArray())

        assertTrue(
            feed.changes(beforeCreate).changes.any { it is Change.Created && it.path == FEED_FILE },
            "a write is not a Created in the feed",
        )

        val beforeUpdate = feed.latestCursor()
        backend.write(FEED_FILE, "two".encodeToByteArray())

        assertTrue(
            feed.changes(beforeUpdate).changes.any { it is Change.Updated && it.path == FEED_FILE },
            "writing over an existing path is not an Updated in the feed",
        )
    }

    @Test
    open fun aDeletionIsReportedAndThePathIsGoneAfterwards() = runTest {
        val feed = backend.changeFeed ?: return@runTest
        backend.write(FEED_FILE, "one".encodeToByteArray())
        val beforeDelete = feed.latestCursor()

        backend.delete(FEED_FILE, recursive = false)

        assertTrue(
            feed.changes(beforeDelete).changes.any { it is Change.Deleted && it.path == FEED_FILE },
            "a delete is not a Deleted in the feed",
        )
        assertFailsWith<NotFoundException> { backend.metadata(FEED_FILE) }
    }

    @Test
    open fun aMoveKeepsBothEndsTheEnginesNeedToTellARenameFromADeletion() = runTest {
        val feed = backend.changeFeed ?: return@runTest
        backend.write(FEED_FILE, "one".encodeToByteArray())
        val beforeMove = feed.latestCursor()

        backend.move(FEED_FILE, FEED_MOVED)

        val moved = feed.changes(beforeMove).changes.filterIsInstance<Change.Moved>()
        assertEquals(1, moved.size, "a move has to be reported as a Move")
        assertEquals(FEED_FILE, moved.single().from)
        assertEquals(FEED_MOVED, moved.single().path)
    }

    /**
     * Streaming, for a backend that has it — and the fallback, for one that does not.
     *
     * The two halves are both assertions. A backend that streams must produce exactly what the whole-file path produces,
     * because two paths that disagree are worse than one: a copy would land different bytes depending on whether the
     * source happened to be large. A backend that declines must still be conformant, since declining is what
     * `BackendCoverageRegistry` records and the engines fall back to `read`/`write`.
     */
    @Test
    fun streamingAgreesWithTheWholeFilePath() = runTest {
        val streaming = backend.streaming
        val path = "streamed.bin"
        val content = ByteArray(3 * STREAM_BUFFER_BYTES + 17) { index -> (index % 251).toByte() }

        if (streaming == null) {
            backend.write(path, content)
            assertContentEquals(content, backend.read(path), "the whole-file path is the contract when there is no stream")
            return@runTest
        }

        val sink = streaming.openSink(path)
        try {
            copyStream(ChunkedSource(content, 4096), sink, bufferBytes = 4096)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }

        assertContentEquals(content, backend.read(path))
        val source = streaming.openSource(path)
        val streamedBack = try {
            source.readAll()
        } finally {
            source.close()
        }
        assertContentEquals(content, streamedBack)
        backend.delete(path, recursive = false)
    }

    @Test
    fun aStreamedSourceOfAnAbsentPathFailsAtOpen() = runTest {
        val streaming = backend.streaming ?: return@runTest

        assertFailsWith<NotFoundException> { streaming.openSource("streamed-absent.bin") }
    }

    @Test
    fun anAbortedSinkLeavesNothingBehind() = runTest {
        val streaming = backend.streaming ?: return@runTest
        val path = "streamed-aborted.bin"

        val sink = streaming.openSink(path)
        sink.write("half a file".encodeToByteArray(), 0, 11)
        sink.abort()

        assertFailsWith<NotFoundException> { backend.metadata(path) }
    }

    @Test
    fun abortingASinkThatAlreadyClosedKeepsWhatItWrote() = runTest {
        val streaming = backend.streaming ?: return@runTest
        val path = "streamed-closed-then-aborted.bin"
        val content = "a finished write".encodeToByteArray()

        val sink = streaming.openSink(path)
        sink.write(content, 0, content.size)
        sink.close()
        sink.abort()

        assertContentEquals(
            content,
            backend.read(path),
            "a cleanup that runs after a successful write must not take the file with it",
        )
        backend.delete(path, recursive = false)
    }

    @Test
    fun abortingTwiceIsSafe() = runTest {
        val streaming = backend.streaming ?: return@runTest
        val path = "streamed-aborted-twice.bin"

        val sink = streaming.openSink(path)
        sink.write("half a file".encodeToByteArray(), 0, 11)
        sink.abort()
        sink.abort()

        assertFailsWith<NotFoundException> { backend.metadata(path) }
    }

    /** A source over a byte array, at a buffer size that is not the engine's, so short reads are exercised. */
    private class ChunkedSource(
        private val bytes: ByteArray,
        private val chunk: Int,
    ) : ByteSource {
        private var offset = 0

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val remaining = bytes.size - this.offset
            if (remaining <= 0) return 0
            val take = minOf(length, minOf(chunk, remaining))
            bytes.copyInto(buffer, offset, this.offset, this.offset + take)
            this.offset += take
            return take
        }

        override suspend fun close() = Unit
    }

    private suspend fun assertNoLeftoverStagingFiles() {
        val leftovers = backend.list("")
            .map { it.path }
            .filter { it.endsWith(STAGING_SUFFIX) || it.endsWith(PARKED_SUFFIX) }

        assertEquals(emptyList(), leftovers, "a staged or parked file was left behind")
    }
}
