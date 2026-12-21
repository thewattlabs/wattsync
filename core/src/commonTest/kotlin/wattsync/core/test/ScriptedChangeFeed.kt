package wattsync.core.test

import wattsync.core.spi.Change
import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ChangePage
import wattsync.core.spi.ValidationException

/**
 * A [ChangeFeed] over a log, as a stand-in for a service that can say what changed.
 *
 * The cursor is the position in the log, so a cursor issued by one call is one the next call accepts, and
 * asking twice with the same cursor answers twice with the same page — which is what makes the engines'
 * "keep the cursor, replay if the run dies" rule testable without a service.
 *
 * [pageSize] is how a test produces a page that does not account for everything: a page that stops before
 * the end of the log reports `complete = false`, which is the field the engines must refuse to delete from.
 */
class ScriptedChangeFeed : ChangeFeed {

    private val log = mutableListOf<Change>()

    /** The most changes one page may carry; the default page carries the whole log. */
    var pageSize: Int = Int.MAX_VALUE

    /** Every cursor the feed was asked for, in order, so a test can see what the engines kept. */
    val asks = mutableListOf<String>()

    /** Appends one change, as the backend that performed it would. */
    fun record(change: Change) {
        log += change
    }

    override suspend fun latestCursor(): String = log.size.toString()

    override suspend fun changes(cursor: String): ChangePage {
        asks += cursor
        val from = cursor.toLongOrNull() ?: throw ValidationException("not a cursor: $cursor")
        if (from < 0 || from > log.size) throw ValidationException("cursor is not one this feed issued: $cursor")
        val pending = log.drop(from.toInt())
        val page = pending.take(pageSize.coerceAtLeast(1))
        val next = from + page.size
        return ChangePage(
            cursor = next.toString(),
            changes = page.toList(),
            complete = next >= log.size,
        )
    }
}
