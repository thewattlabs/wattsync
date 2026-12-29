package wattsync.core.proton.drive

import wattsync.core.paths.Paths
import wattsync.core.proton.ProtonDriveNode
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
 *   the cursor and scanning instead. The refusal tells the connection that its picture of the tree is out of date, because
 *   the run that follows scans — and a scan answered from what this run had already enumerated would confirm the very tree
 *   the service has just said it changed. A page that came out incomplete says the same thing for the same reason: an
 *   event about a folder this run cannot name is a folder it has not read, so the tree it holds is not the tree there is.
 * - Every event in it became a change. An event this client cannot place — a link whose parent folder is not in the run's
 *   index, an event type it does not know — makes the page a window rather than a statement about the whole subtree.
 * - `More` was not still true when the page budget ran out. Proton pages its log, so the feed follows `More` until the
 *   log ends, within a bound: a service that never finished would otherwise become a run that never started.
 *
 * The newer log is light — an event names the link it touched and carries no body — so a page costs two requests rather
 * than one: the page, then every body it names. That is recorded here rather than in the transport because it is a
 * decision about meaning: an event alone says a node changed, and a path comes from the body.
 */
class ProtonDriveFeed(
    private val transport: ProtonDriveTransport,
    private val source: ProtonDriveSource,
    private val index: ProtonNodeIndex,
    private val volumeId: String,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val onStaleTree: () -> Unit = {},
) : ChangeFeed {

    override suspend fun latestCursor(): String = transport.latestEventId(volumeId)

    override suspend fun changes(cursor: String): ChangePage {
        val changes = mutableListOf<Change>()
        var from = cursor
        var pages = 0
        var complete = true
        while (true) {
            val page = try {
                transport.events(volumeId, from)
            } catch (e: ProtonDriveError.CursorInvalid) {
                onStaleTree()
                throw e
            }
            pages += 1
            val bodies = bodiesOf(page.events)
            for (event in page.events) {
                val change = changeOf(event, bodies[event.link?.linkId])
                if (change == null) {
                    complete = false
                } else {
                    changes += change
                }
            }
            from = page.eventId
            if (!page.more) {
                if (!complete) onStaleTree()
                return ChangePage(from, changes, complete)
            }
            if (pages >= maxPages) {
                onStaleTree()
                return ChangePage(from, changes, complete = false)
            }
        }
    }

    /**
     * The bodies of the links a page touched, in one request.
     *
     * The newer log is "light": an event names the link and says whether it is shared or trashed, and nothing about the
     * link's name, size or kind. Every event that changes a path needs those, so a page is read as two calls — the page,
     * then one request for all of its bodies — rather than one request per event. A delete is not in it: the path it
     * happened at is the index's, and a body for a node that is gone is not something to ask for.
     */
    private suspend fun bodiesOf(events: List<ProtonEventDto>): Map<String, ProtonLinkDto> {
        val ids = events.filter { it.changesANode() }.mapNotNull { event -> event.link?.linkId }.distinct()
        if (ids.isEmpty()) return emptyMap()
        return transport.linkDetails(volumeId, ids).associateBy { link -> link.linkId }
    }

    /** Whether the event's own body has to be read for the change to be placed and recorded. */
    private fun ProtonEventDto.changesANode(): Boolean = when (eventType) {
        CREATED, UPDATED, METADATA_UPDATED -> true
        else -> false
    }

    /**
     * One event as a change, or `null` when this client cannot say what path it happened to.
     *
     * `null` is not an error: it is the honest answer for an event about a folder this run has not reached, and it turns
     * the page into a window. What must never happen is a *guessed* path, because a deletion at a guessed path deletes
     * something that was not deleted.
     *
     * What the page says is also what the run's index learns, and that is what makes an incremental run possible at all:
     * the engine probes every path a page names, and a probe is a lookup in the index rather than a listing of the folder
     * that holds it — so a created file that the index did not learn about would read as absent on both sides. Nothing is
     * invented in the recording either: a node is placed at the path the event named, with the size and the kind the
     * link's own body declares, which is exactly what enumerating the folder would have produced.
     *
     * A metadata event is the one case the light log leaves to arithmetic: it says a link's metadata changed, and the
     * body says where that link now sits and what it is called. Both a rename and a move between folders arrive as this
     * event, and both are placed the same way — at the path the body names now — so the only thing that decides between
     * them is whether that path differs from the one the index remembers. A metadata event whose body names the same path
     * is a size or a timestamp moving, which is [Change.Updated].
     */
    private suspend fun changeOf(event: ProtonEventDto, link: ProtonLinkDto?): Change? {
        val named = event.link ?: return null
        val change = when (event.eventType) {
            CREATED -> link?.let { childPath(it) }?.let { Change.Created(it) }
            UPDATED -> pathOf(named.linkId)?.takeIf { link != null }?.let { Change.Updated(it) }
            DELETED -> pathOf(named.linkId)?.let { Change.Deleted(it) }
            METADATA_UPDATED -> {
                val from = pathOf(named.linkId) ?: return null
                val now = link?.let { childPath(it) } ?: return null
                if (now == from) Change.Updated(from) else Change.Moved(path = now, from = from)
            }
            else -> null
        } ?: return null
        record(change, link)
        return change
    }

    /** Teaches the run's index what the page just said about one link. */
    private fun record(change: Change, link: ProtonLinkDto?) {
        when (change) {
            is Change.Created -> if (link != null) {
                index.put(
                    ProtonDriveNode(
                        path = change.path,
                        isDirectory = link.isDirectory,
                        sizeBytes = link.size,
                        modifiedAtEpochMillis = null,
                        uid = link.linkId,
                    ),
                )
            }
            is Change.Updated -> {
                val size = link?.size ?: return
                index.node(change.path)?.let { index.put(it.copy(sizeBytes = size)) }
            }
            is Change.Deleted -> index.removeSubtree(change.path)
            is Change.Moved -> {
                val uid = link?.linkId ?: return
                index.nodeByUid(uid)?.let { index.put(it.copy(path = change.path)) }
            }
        }
    }

    /** Where a link that the index has not seen yet now sits, or `null` when its parent folder is unknown. */
    private fun childPath(link: ProtonLinkDto): String? =
        parentPath(link.parentLinkId)?.let { parent -> pathIn(parent, nameOf(link.parentLinkId, link.encryptedName)) }

    /** Where a link the index knows sits, by uid: the index is what remembers a path between events. */
    private fun pathOf(uid: String): String? = index.nodeByUid(uid)?.path

    private fun parentPath(uid: String): String? = pathOf(uid) ?: return null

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
