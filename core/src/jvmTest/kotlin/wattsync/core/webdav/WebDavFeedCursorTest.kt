package wattsync.core.webdav

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import wattsync.core.spi.Change

/**
 * The cursor a WebDAV feed persists, and the diff it exists to make possible.
 *
 * Both are pure functions of what a server said, which is why they are pinned here rather than through the mock: the
 * pairing rule below is the one place this feed *infers* something WebDAV never states, and an inference deserves a table.
 */
class WebDavFeedCursorTest {

    @Test
    fun aCursorSurvivesItsOwnEncoding() {
        val entries = mapOf(
            "" to directory("etag-root"),
            "sub" to directory("etag-sub"),
            "sub/report.txt" to file("etag-a", 10),
            "my dir/Äpfel & Co 100%.txt" to file(null, 0),
        )
        val decoded = roundTrip(WebDavFeedCursor(entries, syncToken = "http://nextcloud/sync/token-7"))

        assertEquals(entries.keys, decoded.entries.keys)
        assertEquals(entries, decoded.entries)
        assertEquals("http://nextcloud/sync/token-7", decoded.syncToken)
    }

    @Test
    fun aCursorWithNoTokenIsStillACursor() {
        val decoded = roundTrip(WebDavFeedCursor(mapOf("a.txt" to file("etag-a", 1)), syncToken = null))

        assertEquals(null, decoded.syncToken)
        assertEquals(setOf("a.txt"), decoded.entries.keys)
    }

    @Test
    fun aCursorThisClientDidNotWriteIsRefusedRatherThanGuessed() {
        assertFailsWith<WebDavCursorInvalid> { WebDavFeedCursor.decode("0") }
        assertFailsWith<WebDavCursorInvalid> { WebDavFeedCursor.decode("wdb1:not-base64-at-all!!") }
        assertFailsWith<WebDavCursorInvalid> { WebDavFeedCursor.decode("wdb1:" + "AAAA") }
    }

    @Test
    fun aPathThatWasWrittenIsACreationAndOneThatChangedIsAnUpdate() {
        val recorded = mapOf("a.txt" to file("etag-a", 1), "b.txt" to file("etag-b", 1))
        val present = mapOf("a.txt" to file("etag-a", 1), "b.txt" to file("etag-b2", 2), "c.txt" to file("etag-c", 3))

        val changes = webDavChanges(recorded, present)

        assertEquals(
            listOf<Change>(Change.Updated("b.txt"), Change.Created("c.txt")),
            changes,
            "an unchanged entry stays out of the page, and the two that moved are the two that are reported",
        )
    }

    @Test
    fun aPathThatVanishedIsADeletionReportedOnceForItsWholeSubtree() {
        val recorded = mapOf(
            "sub" to directory("etag-sub"),
            "sub/a.txt" to file("etag-a", 1),
            "sub/deep/b.txt" to file("etag-b", 1),
            "keep.txt" to file("etag-k", 1),
        )

        val changes = webDavChanges(recorded, mapOf("keep.txt" to file("etag-k", 1)))

        assertEquals(listOf(Change.Deleted("sub")), changes, "a removed folder is one deletion, not one per file")
    }

    @Test
    fun aRenameIsAMoveOnlyWhenTheAnswerLeavesNoDoubt() {
        val recorded = mapOf("old.txt" to file("etag-x", 5))
        val present = mapOf("new.txt" to file("etag-x", 5))

        assertEquals(
            listOf<Change>(Change.Moved(path = "new.txt", from = "old.txt")),
            webDavChanges(recorded, present),
        )
    }

    @Test
    fun twoCandidatesForTheSameContentAreNotAPairing() {
        val recorded = mapOf("one.txt" to file("etag-same", 5), "two.txt" to file("etag-same", 5))
        val present = mapOf("three.txt" to file("etag-same", 5))

        val changes = webDavChanges(recorded, present)

        assertTrue(changes.none { it is Change.Moved }, "an ambiguous pairing has to stay a delete and a create: $changes")
        assertTrue(changes.contains(Change.Created("three.txt")))
        assertTrue(changes.contains(Change.Deleted("one.txt")))
        assertTrue(changes.contains(Change.Deleted("two.txt")))
    }

    @Test
    fun aDifferentLengthIsNotAPairingEvenWithTheSameEtag() {
        val recorded = mapOf("old.txt" to file("etag-x", 5))
        val present = mapOf("new.txt" to file("etag-x", 9))

        val changes = webDavChanges(recorded, present)

        assertTrue(changes.none { it is Change.Moved }, "content that is not the same length is not a rename: $changes")
        assertEquals(listOf(Change.Created("new.txt"), Change.Deleted("old.txt")), changes.sortedBy { it.path })
    }

    @Test
    fun aCollectionWhoseEtagMovedIsNotAnUpdate() {
        val recorded = mapOf("sub" to directory("etag-sub-1"))
        val present = mapOf("sub" to directory("etag-sub-2"))

        assertEquals(emptyList(), webDavChanges(recorded, present), "a folder's etag churns with its children")
    }

    @Test
    fun theRootIsNeverAChange() {
        val recorded = mapOf("" to directory("etag-root-1"), "a.txt" to file("etag-a", 1))
        val present = mapOf("" to directory("etag-root-2"), "a.txt" to file("etag-a", 1))

        assertEquals(emptyList(), webDavChanges(recorded, present))
    }

    @Test
    fun aPathThatBecameADirectoryIsReportedEvenThoughFoldersAreNotUpdatedOnTheirOwn() {
        val recorded = mapOf("thing" to file("etag-a", 3))
        val present = mapOf("thing" to directory("etag-col"))

        assertEquals(listOf<Change>(Change.Updated("thing")), webDavChanges(recorded, present))
    }

    private fun file(etag: String?, size: Long) = WebDavFeedEntry(
        etag = etag,
        sizeBytes = size,
        modifiedAtEpochMillis = 1L,
        isDirectory = false,
    )

    private fun directory(etag: String?) = WebDavFeedEntry(
        etag = etag,
        sizeBytes = null,
        modifiedAtEpochMillis = 1L,
        isDirectory = true,
    )

    private fun roundTrip(cursor: WebDavFeedCursor): WebDavFeedCursor = WebDavFeedCursor.decode(cursor.encode())
}
