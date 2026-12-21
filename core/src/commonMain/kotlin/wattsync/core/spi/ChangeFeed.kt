package wattsync.core.spi

/**
 * What changed under a root since a cursor, for a service that can say.
 *
 * Proton's rule is the reason this exists: a third-party client has to synchronise from Drive's events
 * rather than poll the API or walk the tree, and the limit that punishes the alternative is per session and
 * per user — shared with Proton's own clients. The cost is not Proton's alone, though, which is why the
 * contract lives here rather than in a Proton adapter: a full recursive listing per run is what every
 * backend in this tree pays today.
 *
 * A feed is optional ([Backend.changeFeed] defaults to `null`) because a local directory genuinely has
 * nothing better than a scan. The engines prefer a feed when one exists and fall back to the scan
 * otherwise, and [ChangePage.complete] is what keeps that safe: a page that does not account for the whole
 * subtree must never be read as "everything else was deleted".
 *
 * A cursor is opaque to the engines — a string a service issued and will accept back. Nothing here assumes
 * it is a number, sorted, or stable across sessions.
 */
interface ChangeFeed {

    /** A cursor that asks for everything after this moment. Persist it per pair and per side. */
    suspend fun latestCursor(): String

    /** The changes after [cursor], with the cursor to keep for next time. */
    suspend fun changes(cursor: String): ChangePage
}

/**
 * One page of a [ChangeFeed].
 *
 * [cursor] is where the next call starts: the service's own, never one this tree invents.
 *
 * [complete] is the field that makes deletion safe. `true` means the page accounts for the whole rooted
 * subtree — so a path that is absent really is gone. `false` means the page is a window: more happened than
 * fits, or the service cannot say, and a run must not delete anything from it. See
 * `DeletionSafety.requireCompleteChangeCoverage`.
 */
data class ChangePage(
    val cursor: String,
    val changes: List<Change>,
    val complete: Boolean,
)

/**
 * One change, in the path language the rest of the tree speaks.
 *
 * [Change.Moved] carries both ends because the engines keep state per path: a move within a pair's root is
 * a rename there, and a move that leaves the root is a deletion for that pair's purposes.
 */
sealed interface Change {
    val path: String

    data class Created(override val path: String) : Change

    data class Updated(override val path: String) : Change

    data class Deleted(override val path: String) : Change

    data class Moved(override val path: String, val from: String) : Change
}
