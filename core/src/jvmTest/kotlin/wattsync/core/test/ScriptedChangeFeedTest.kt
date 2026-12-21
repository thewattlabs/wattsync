package wattsync.core.test

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import wattsync.core.spi.Change
import wattsync.core.spi.ValidationException

/**
 * The feed the fake backend answers with: a cursor per position in a log.
 *
 * It exists so the rules around a feed can be measured — that a page which does not cover everything says
 * so, and that a cursor this feed never issued is refused rather than silently answering with the whole log.
 */
class ScriptedChangeFeedTest {

    @Test
    fun aPageThatStopsBeforeTheEndSaysItDoesNotCoverEverything() = runBlocking {
        val feed = ScriptedChangeFeed()
        feed.record(Change.Created("one.txt"))
        feed.record(Change.Created("two.txt"))
        feed.record(Change.Created("three.txt"))
        feed.pageSize = 2

        val first = feed.changes("0")

        assertEquals(2, first.changes.size)
        assertFalse(first.complete, "a page that left something behind claimed to cover everything")
        assertEquals("2", first.cursor)

        val second = feed.changes(first.cursor)

        assertEquals(1, second.changes.size)
        assertTrue(second.complete, "the page that reached the end is the one that covers everything")
    }

    @Test
    fun aCursorThisFeedNeverIssuedIsRefused() = runBlocking {
        val feed = ScriptedChangeFeed()
        feed.record(Change.Created("one.txt"))

        assertFailsWith<ValidationException> { feed.changes("not-a-cursor") }
        assertFailsWith<ValidationException> { feed.changes("-1") }
        assertFailsWith<ValidationException> { feed.changes("99") }
        assertEquals("1", feed.changes("0").cursor)
    }

    @Test
    fun replayingACursorAnswersTheSamePage() = runBlocking {
        val feed = ScriptedChangeFeed()
        feed.record(Change.Created("one.txt"))
        feed.record(Change.Deleted("one.txt"))

        assertEquals(feed.changes("0"), feed.changes("0"))
        assertEquals(listOf("0", "0"), feed.asks)
    }

    @Test
    fun theNewestCursorHasNothingBehindIt() = runBlocking {
        val feed = ScriptedChangeFeed()
        feed.record(Change.Created("one.txt"))

        val page = feed.changes(feed.latestCursor())

        assertEquals(0, page.changes.size)
        assertTrue(page.complete)
    }
}
