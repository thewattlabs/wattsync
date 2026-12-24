package wattsync.core.webdav

import kotlin.io.encoding.Base64
import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.Change

/**
 * A cursor WebDAV will not resume from, so the tree has to be walked again.
 *
 * The engines treat it the way they treat Proton's: forget the cursor, scan once, keep a fresh one. Nothing here
 * answers the refusal with an empty page, because an empty page reads as "nothing remains" and a refused cursor says
 * only that this client's picture of the tree is out of date.
 *
 * It is thrown for a token the server refuses (RFC 6578's 403, 409 and 507) and for a cursor this client cannot read.
 * A cursor nobody can decode is the same situation as one the server retired: the state it holds is lost, and a scan is
 * the only honest way back.
 */
class WebDavCursorInvalid(val cursor: String, message: String, cause: Throwable? = null) :
    BackendException(message, cause)

/**
 * What one path looked like when a cursor was issued.
 *
 * Etags are the strong half of a WebDAV comparison, so they are kept exactly as the server sent them; the size and the
 * modification time are there for the servers that answer no `getetag` at all, where "same length and same second" is
 * the only signal there is.
 */
internal data class WebDavFeedEntry(
    val etag: String?,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
    val isDirectory: Boolean,
) {
    /** Whether two observations of one path describe different content, or the same content twice. */
    fun differsFrom(other: WebDavFeedEntry): Boolean =
        if (etag != null && other.etag != null) etag != other.etag
        else sizeBytes != other.sizeBytes || modifiedAtEpochMillis != other.modifiedAtEpochMillis
}

/**
 * The state one `changes` call needs, carried inside the cursor itself.
 *
 * WebDAV has no event log and no change token of its own — no server can say what happened while the app was closed —
 * so the only honest source of a delta is a comparison against what the previous run recorded. That record has to live
 * somewhere the engines already persist, and the cursor they persist per pair and per side is exactly that place: this
 * cursor *is* the previous tree, which makes the feed stateless and restart-safe instead of a cache that quietly goes
 * stale.
 *
 * The cost is stated rather than hidden: the cursor grows with the tree — tens of bytes per path, so a few hundred
 * kilobytes for tens of thousands of files — and it is rewritten once per run. That is cheaper than the alternative this
 * issue exists to remove, a `PROPFIND` per directory per run, and it is bounded by the pair's root rather than by the
 * server.
 *
 * [syncToken] is the server's own cursor when the collection advertises `sync-collection` (RFC 6578); the entry map is
 * kept beside it because a token says which paths changed but never what a deleted path used to be, and that is what
 * tells a rename from a delete followed by an unrelated create.
 */
internal class WebDavFeedCursor(
    val entries: Map<String, WebDavFeedEntry>,
    val syncToken: String?,
) {

    fun encode(): String {
        val text = buildString {
            append(FORMAT)
            append('\n')
            append(syncToken ?: NO_TOKEN)
            for (path in entries.keys.sorted()) {
                val entry = entries.getValue(path)
                append('\n')
                append(if (entry.isDirectory) '1' else '0')
                append('\t')
                append(entry.etag ?: NO_TOKEN)
                append('\t')
                append(entry.sizeBytes?.toString() ?: NO_TOKEN)
                append('\t')
                append(entry.modifiedAtEpochMillis?.toString() ?: NO_TOKEN)
                append('\t')
                append(Paths.percentEncodeSegment(path))
            }
        }
        return PREFIX + Base64.UrlSafe.encode(text.encodeToByteArray())
    }

    companion object {
        private const val PREFIX = "wdb1:"
        private const val FORMAT = "wattsync-webdav-feed-1"
        private const val NO_TOKEN = "-"

        /**
         * The state [encode] wrote, or a [WebDavCursorInvalid].
         *
         * A cursor this client cannot read is reported as such rather than as a corrupt-state exception: the caller's
         * answer to both is one scan, and the engines already do that for this type.
         */
        fun decode(cursor: String): WebDavFeedCursor {
            val payload = cursor.removePrefix(PREFIX)
            if (payload == cursor) throw WebDavCursorInvalid(cursor, "the cursor was not issued by this backend")
            val text = try {
                Base64.UrlSafe.decode(payload).decodeToString()
            } catch (e: IllegalArgumentException) {
                throw WebDavCursorInvalid(cursor, "the cursor is not readable", e)
            }
            val lines = text.split('\n')
            if (lines.size < 2 || lines[0] != FORMAT) {
                throw WebDavCursorInvalid(cursor, "the cursor is not in a format this client wrote")
            }
            val token = lines[1].takeIf { it != NO_TOKEN }
            val entries = LinkedHashMap<String, WebDavFeedEntry>(lines.size - 2)
            for (line in lines.drop(2)) {
                if (line.isEmpty()) continue
                val fields = line.split('\t')
                if (fields.size != 5) throw WebDavCursorInvalid(cursor, "a cursor entry has ${fields.size} fields")
                val directory = when (fields[0]) {
                    "0" -> false
                    "1" -> true
                    else -> throw WebDavCursorInvalid(cursor, "a cursor entry has no kind")
                }
                val path = Paths.normalize(Paths.percentDecode(fields[4]))
                entries[path] = WebDavFeedEntry(
                    etag = fields[1].takeIf { it != NO_TOKEN },
                    sizeBytes = fields[2].takeIf { it != NO_TOKEN }?.toLongOrNull(),
                    modifiedAtEpochMillis = fields[3].takeIf { it != NO_TOKEN }?.toLongOrNull(),
                    isDirectory = directory,
                )
            }
            return WebDavFeedCursor(entries, token)
        }
    }
}

/**
 * What a page says changed, given the tree it recorded and the tree a response just described.
 *
 * [present] is every path the answer accounted for — for a conditional walk that is the whole tree, for a
 * `sync-collection` report it is the previous tree with the reported members applied — so a path missing from it is a
 * path the server says is gone. That is why the tiers can share this function while differing completely in how they ask.
 *
 * Three answers, in this order:
 *
 * - **Deleted** paths are the deepest sensible ones: a deleted directory is reported once, not once per file under it,
 *   because the engines delete recursively and a storm of paths under a folder they are about to remove is noise.
 *
 * A directory that changed is *not* an update. A collection's etag moves whenever anything below it changes — that is what
 * makes the conditional walk cheap — so reporting it would tell the engine to copy a folder on every write under it, work
 * that means nothing. A directory still arrives as a creation or a deletion, which are the two things a folder can be.
 * - **Created** and **Updated** come from comparing the recorded entry with the observed one, which is what keeps a
 *   touch that changed no content out of the page.
 * - **Moved** is only claimed when the answer leaves no doubt: one vanished path and one new path with the same etag and
 *   the same size, with nothing else matching either. WebDAV has no identity to follow across a rename, so a pairing a
 *   human would hesitate over is reported as a delete and a create instead — which is more work for the engine and never
 *   wrong, where a guessed pairing would rename a file that was never renamed.
 */
internal fun webDavChanges(
    recorded: Map<String, WebDavFeedEntry>,
    present: Map<String, WebDavFeedEntry>,
): List<Change> {
    val created = present.keys.filter { it.isNotEmpty() && !recorded.containsKey(it) }.toSortedSet()
    val updated = present.keys
        .filter { path -> path.isNotEmpty() }
        .filter { path ->
            val before = recorded[path] ?: return@filter false
            val after = present.getValue(path)
            if (before.isDirectory && after.isDirectory) false else before.differsFrom(after)
        }
        .toSortedSet()
    val deleted = rememberedDeletions(recorded.keys, present.keys).toSortedSet()

    val moves = pairMoves(recorded, present, created, deleted)

    val changes = mutableListOf<Change>()
    changes += moves
    for (path in created) changes += Change.Created(path)
    for (path in updated) changes += Change.Updated(path)
    for (path in deleted) changes += Change.Deleted(path)
    return changes.sortedWith(compareBy { it.path })
}

/** The paths [recorded] holds and [present] does not, with no path whose parent vanished already. */
private fun rememberedDeletions(recorded: Set<String>, present: Set<String>): Set<String> {
    val vanished = recorded.filter { it.isNotEmpty() && !present.contains(it) }.toSet()
    return vanished
        .filterNot { path -> ancestorsOf(path).any { it in vanished } }
        .toSet()
}

private fun ancestorsOf(path: String): List<String> {
    val ancestors = mutableListOf<String>()
    var current = path
    while (true) {
        val parent = current.substringBeforeLast('/', "")
        if (parent == current || parent.isEmpty()) return ancestors
        ancestors += parent
        current = parent
    }
}

private fun pairMoves(
    recorded: Map<String, WebDavFeedEntry>,
    present: Map<String, WebDavFeedEntry>,
    created: MutableSet<String>,
    deleted: MutableSet<String>,
): List<Change> {
    val createdByEtag = created.groupBy { present.getValue(it).etag }
    val deletedByEtag = deleted.groupBy { recorded.getValue(it).etag }
    val moves = mutableListOf<Change>()
    for ((etag, candidates) in createdByEtag) {
        if (etag == null || candidates.size != 1) continue
        val sources = deletedByEtag[etag] ?: continue
        if (sources.size != 1) continue
        val target = candidates.single()
        val source = sources.single()
        val targetEntry = present.getValue(target)
        val sourceEntry = recorded.getValue(source)
        if (targetEntry.sizeBytes != sourceEntry.sizeBytes) continue
        if (targetEntry.isDirectory != sourceEntry.isDirectory) continue
        created.remove(target)
        deleted.remove(source)
        moves += Change.Moved(path = target, from = source)
    }
    return moves
}
