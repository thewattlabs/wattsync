package wattsync.core.proton.drive

import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.paths.Paths
import wattsync.core.proton.ProtonDriveSourceException
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.spi.Change
import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ChangePage

/**
 * Drive's event log as a [ChangeFeed], in the path language the engines speak.
 *
 * This is the difference between a run that walks the tree and a run that asks what happened: Proton gives a client a
 * cursor per volume and answers the events after it, and Proton's own rules make using it the expected shape rather than
 * an optimisation — a full recursive listing per run is what its per-session limits punish.
 *
 * A page is [ChangePage.complete] only when three things hold, and each is a way a deletion could be applied to the wrong
 * tree:
 *
 * - Proton did not ask for a refresh. A stale cursor is a [ProtonDriveError.CursorInvalid] and is *thrown*, not answered
 *   as an empty page: an empty page would read as "nothing remains", and `BackupEngine` treats a refusal by forgetting
 *   the cursor and scanning instead.
 * - Every event in it became a change. An event this client cannot place — a link whose parent folder is not in the run's
 *   index, an event type it does not know — makes the page a window rather than a statement about the whole subtree.
 * - More was not still `1` when the page budget ran out. Proton pages its log, so the feed follows `More` until the log
 *   ends, within a bound: a service that never finished would otherwise become a run that never started.
 */
class ProtonDriveFeed(
    private val transport: ProtonDriveTransport,
    private val source: ProtonDriveSource,
    private val index: ProtonNodeIndex,
    private val volumeId: String,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
) : ChangeFeed {

    override suspend fun latestCursor(): String = transport.latestEventId(volumeId)

    override suspend fun changes(cursor: String): ChangePage {
        val changes = mutableListOf<Change>()
        var from = cursor
        var pages = 0
        var complete = true
        while (true) {
            val page = transport.events(volumeId, from)
            pages += 1
            for (event in page.events) {
                val change = changeOf(event)
                if (change == null) {
                    complete = false
                } else {
                    changes += change
                }
            }
            from = page.eventId
            if (page.more == 0) return ChangePage(from, changes, complete)
            if (pages >= maxPages) return ChangePage(from, changes, complete = false)
        }
    }

    /**
     * One event as a change, or `null` when this client cannot say what path it happened to.
     *
     * `null` is not an error: it is the honest answer for an event about a folder this run has not reached, and it turns
     * the page into a window. What must never happen is a *guessed* path, because a deletion at a guessed path deletes
     * something that was not deleted.
     */
    private fun changeOf(event: ProtonEventDto): Change? {
        val link = event.link ?: return null
        return when (event.eventType) {
            CREATED -> childPath(link)?.let { Change.Created(it) }
            UPDATED -> pathOf(link.linkId)?.let { Change.Updated(it) }
            DELETED -> pathOf(link.linkId)?.let { Change.Deleted(it) }
            METADATA_UPDATED -> {
                val from = pathOf(link.linkId) ?: return null
                val renamed = renamedChildPath(event, link) ?: return null
                Change.Moved(path = renamed, from = from)
            }
            else -> null
        }
    }

    /** Where a link that the index has not seen yet now sits, or `null` when its parent folder is unknown. */
    private fun childPath(link: ProtonLinkDto): String? =
        parentPath(link.parentLinkId)?.let { parent -> pathIn(parent, nameOf(link.parentLinkId, link.encryptedName)) }

    /** Where a link the index knows sits, by uid: the index is what remembers a path between events. */
    private fun pathOf(uid: String): String? = index.nodeByUid(uid)?.path

    private fun parentPath(uid: String): String? = pathOf(uid) ?: return null

    /** Where a renamed link went: the event carries the new name, encrypted to the same parent folder's key. */
    private fun renamedChildPath(event: ProtonEventDto, link: ProtonLinkDto): String? {
        val encrypted = event.data?.get("Name")?.jsonPrimitive?.content ?: return null
        return parentPath(link.parentLinkId)?.let { parent -> pathIn(parent, nameOf(link.parentLinkId, encrypted)) }
    }

    private fun nameOf(parentUid: String, encryptedName: String): String = try {
        source.nameOf(parentUid, encryptedName)
    } catch (e: ProtonDriveSourceException) {
        throw e
    } catch (e: ProtonKeyException) {
        throw ProtonDriveSourceException("an event's name could not be read: ${e.message}", e)
    }

    private fun pathIn(parent: String, name: String): String = Paths.join(parent, name)

    companion object {
        /** How many pages of Proton's log one call follows before calling the page a window. */
        const val DEFAULT_MAX_PAGES: Int = 100

        /** Proton's own event numbering, from `go-proton-api`'s `event_drive_types.go`. */
        const val DELETED: Int = 0
        const val CREATED: Int = 1
        const val UPDATED: Int = 2
        const val METADATA_UPDATED: Int = 3
    }
}
