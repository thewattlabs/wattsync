package wattsync.core.webdav

import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ChangePage
import wattsync.core.spi.NotFoundException

/** One directory's own entry and the children a `PROPFIND Depth: 1` returned, as the feed reads them. */
internal data class WebDavListing(val self: DavEntry?, val children: List<DavEntry>)

/** One path a `sync-collection` report named: its properties, or the fact that it is gone. */
internal data class WebDavSyncMember(val path: String, val entry: WebDavFeedEntry?)

/** A `sync-collection` report with its hrefs already turned into the paths the rest of the tree speaks. */
internal data class WebDavSyncReport(
    val token: String?,
    val members: List<WebDavSyncMember>,
    val truncated: Boolean,
)

/**
 * WebDAV's changes, worked out from what this client recorded last time.
 *
 * There is no event log to resume from: a WebDAV server can list a tree and can say whether a collection changed, and that
 * is the whole of the protocol's memory. So the feed compares — and it makes the comparison cheap in two ways, worst case
 * second:
 *
 * **`sync-collection` (RFC 6578), where the server advertises it.** One `REPORT` answers the paths that changed since the
 * server's own token, with their properties, and `404` for the ones that are gone. Nothing is walked. A refused token is a
 * [WebDavCursorInvalid]: the engines forget the cursor and scan once, which is the only honest answer to "I no longer know
 * what changed".
 *
 * **Conditional `PROPFIND`, everywhere else.** The cursor records each collection's etag, so every directory is asked
 * whether it is still the one recorded and an unchanged directory answers `304` — its whole subtree is unchanged, and the
 * walk stops there instead of descending. A server that ignores the header answers the listing, which costs what a scan
 * costs and never claims a change did not happen.
 *
 * Both tiers produce the same two things — which paths are there with which entries, and which the server says are gone —
 * and [webDavChanges] turns either into the changes the engines act on. What the tiers differ in is the bill: a `REPORT` is
 * one request, while a conditional walk is one per unchanged *region* rather than one per directory.
 *
 * A page is [ChangePage.complete] when the answer accounts for the whole subtree: a walk that reached every directory, or a
 * report the server did not truncate. A refused token is thrown and a truncated report is flagged, never answered as an
 * empty page, because an empty page reads as "nothing remains".
 */
class WebDavChangeFeed internal constructor(private val backend: WebDavBackend) : ChangeFeed {

    /**
     * A cursor for "everything from now on".
     *
     * A server that speaks `sync-collection` answers the initial report — every member plus a token — so the bootstrap is
     * one request. Everywhere else it is a walk, which costs what the run's own scan costs and happens once per backend
     * instance rather than once per change.
     */
    override suspend fun latestCursor(): String {
        val report = if (backend.syncCollectionSupported()) backend.syncReport(syncToken = null) else null
        if (report != null) {
            val entries = LinkedHashMap<String, WebDavFeedEntry>()
            entries[ROOT] = rootEntry()
            for (member in report.members) {
                member.entry?.let { entries[member.path] = it }
            }
            return WebDavFeedCursor(entries, syncToken = report.token).encode()
        }
        return WebDavFeedCursor(backend.feedSnapshot(), syncToken = null).encode()
    }

    /**
     * What changed since [cursor].
     *
     * The tiers are tried in the order the server allows: the recorded token first, the conditional walk otherwise. A
     * cursor with no token was written when the server had no `sync-collection`, and is answered by the walk even if the
     * server would now accept a report — the recorded etags are what the walk needs, and they are all there.
     */
    override suspend fun changes(cursor: String): ChangePage {
        val state = WebDavFeedCursor.decode(cursor)
        val token = state.syncToken
        val report = if (token != null && backend.syncCollectionSupported()) backend.syncReport(token) else null
        return if (report != null) fromReport(state, report) else fromWalk(state)
    }

    /**
     * A report's answer as a page.
     *
     * The recorded entries are carried forward and the reported members applied to them, which is what makes the page a
     * statement about the whole subtree rather than about the paths the server happened to mention: a path nobody
     * mentioned is a path that did not change, not a path that vanished. A directory the report says is gone takes its
     * subtree with it.
     */
    private fun fromReport(state: WebDavFeedCursor, report: WebDavSyncReport): ChangePage {
        val present = LinkedHashMap(state.entries)
        for (member in report.members) {
            val entry = member.entry
            if (entry == null) {
                forget(present, member.path)
            } else {
                present[member.path] = entry
            }
        }
        return ChangePage(
            cursor = WebDavFeedCursor(present, report.token ?: state.syncToken).encode(),
            changes = webDavChanges(state.entries, present),
            complete = !report.truncated,
        )
    }

    private suspend fun fromWalk(state: WebDavFeedCursor): ChangePage {
        val present = LinkedHashMap<String, WebDavFeedEntry>()
        present[ROOT] = state.entries[ROOT] ?: rootEntry()
        walk(state, ROOT, present)
        return ChangePage(
            cursor = WebDavFeedCursor(present, syncToken = null).encode(),
            changes = webDavChanges(state.entries, present),
            complete = true,
        )
    }

    /**
     * One directory of the conditional walk.
     *
     * A `304` copies the recorded subtree forward, which keeps the cursor as complete as it was without re-reading it; a
     * `207` compares this directory's children against the recorded ones and descends into each child that is a
     * directory, with that child's own conditional request. A path that is no longer listed is simply not copied forward,
     * and [webDavChanges] reports it as deleted once for the whole subtree.
     */
    private suspend fun walk(state: WebDavFeedCursor, dir: String, present: MutableMap<String, WebDavFeedEntry>) {
        val recorded = state.entries[dir]
        val listing = try {
            backend.feedListing(dir, ifNoneMatch = recorded?.etag)
        } catch (gone: NotFoundException) {
            forget(present, dir)
            return
        }
        if (listing == null) {
            carryOver(state, dir, present)
            return
        }
        listing.self?.let { present[dir] = backend.entryOf(it) }
        for (child in listing.children) {
            val relative = backend.relativePath(child.href) ?: continue
            present[relative] = backend.entryOf(child)
            if (child.isCollection) walk(state, relative, present)
        }
    }

    /** Puts the recorded entries of an unchanged subtree back into [present], so the cursor forgets nothing. */
    private fun carryOver(state: WebDavFeedCursor, dir: String, present: MutableMap<String, WebDavFeedEntry>) {
        for ((path, entry) in state.entries) {
            if (isUnder(path, dir)) present[path] = entry
        }
    }

    private fun forget(present: MutableMap<String, WebDavFeedEntry>, path: String) {
        present.remove(path)
        present.keys.filter { it != path && isUnder(it, path) }.forEach { present.remove(it) }
    }

    /** Whether [path] is [dir] or inside it, with the root as the one path that is a prefix of everything. */
    private fun isUnder(path: String, dir: String): Boolean =
        path == dir || dir.isEmpty() || path.startsWith("$dir/")

    private fun rootEntry(): WebDavFeedEntry = WebDavFeedEntry(
        etag = null,
        sizeBytes = null,
        modifiedAtEpochMillis = null,
        isDirectory = true,
    )

    private companion object {
        const val ROOT = ""
    }
}
