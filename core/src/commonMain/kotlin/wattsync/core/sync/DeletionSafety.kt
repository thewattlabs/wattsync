package wattsync.core.sync

import wattsync.core.spi.BackendException
import wattsync.core.spi.Change
import wattsync.core.spi.ChangePage

class DeletionSafetyException(message: String) : BackendException(message)

object DeletionSafety {

    const val DEFAULT_MIN_ABSOLUTE_DELETIONS = 5
    const val DEFAULT_MAX_DELETION_FRACTION = 0.25

    /**
     * Refuses to act on deletions from a change-feed page that is not the whole story.
     *
     * A page is a window: the service may have more to say, or may have said nothing about part of the tree.
     * Deleting from that window would read "this page does not mention the file" as "the file is gone", which
     * is the same mistake [requireCompleteScan] guards against for a listing — with the same consequence, since
     * the engine deletes on the other side of the pair.
     *
     * [root] is the pair side's root, and it matters because a feed belongs to the backend rather than to the
     * pair: a change outside it is not this pair's business, and a path that is not inside the root cannot be
     * used to decide that anything inside it was deleted.
     */
    fun requireCompleteChangeCoverage(side: String, page: ChangePage, root: String = "") {
        if (!page.complete) {
            throw DeletionSafetyException(
                "refusing to act on deletions from the $side change feed: the page covers only part of the " +
                    "tree, so a path it does not mention is not a path that is gone. This run will fall back " +
                    "to a full scan. No file was deleted.",
            )
        }
        val escaped = page.changes.filterNot { isWithinRoot(it, root) }
        if (escaped.isNotEmpty()) {
            throw DeletionSafetyException(
                "refusing to act on deletions from the $side change feed: it reported " +
                    "${escaped.size} path(s) outside this pair's root, starting with ${escaped.first().path}. " +
                    "No file was deleted.",
            )
        }
    }

    /** Whether [change] names a path under [root]; a move is judged by both of its ends. */
    private fun isWithinRoot(change: Change, root: String): Boolean {
        if (!isUnder(change.path, root)) return false
        return change !is Change.Moved || isUnder(change.from, root)
    }

    private fun isUnder(path: String, root: String): Boolean {
        val normalizedRoot = if (root.isEmpty()) "" else root.trimEnd('/')
        val normalizedPath = path.trimStart('/')
        if (normalizedRoot.isEmpty()) return normalizedPath.isNotEmpty()
        return normalizedPath.startsWith("$normalizedRoot/")
    }

    fun requireCompleteScan(side: String, failure: String?) {
        if (failure != null) {
            throw DeletionSafetyException(
                "refusing to propagate changes: the $side scan was incomplete ($failure). " +
                    "No file was deleted or overwritten.",
            )
        }
    }

    /**
     * A backup whose source suddenly looks empty is almost always a lost permission or a failed
     * listing, not an intentional cleanup, so it needs an explicit opt-in before the target is
     * emptied.
     */
    fun requireNonEmptyBackupSource(
        sourceFiles: Int,
        targetFiles: Int,
        allowMassDeletion: Boolean,
    ) {
        if (allowMassDeletion) return
        if (sourceFiles == 0 && targetFiles > 0) {
            throw DeletionSafetyException(
                "refusing to delete $targetFiles files from the target: the source folder scanned empty. " +
                    "This is usually a revoked permission or a failed scan. Re-run with mass deletion " +
                    "allowed for this pair if the source really is empty.",
            )
        }
    }

    /**
     * Refuses a plan that empties one side, or takes most of a large one.
     *
     * A side that is about to lose every file it has is the shape of a scan that saw less than what
     * is there, so that case needs the opt-in whatever the count — applying the absolute floor to it
     * let a folder of four files disappear as silently as a folder of four thousand.
     *
     * The floor stays for a single file: someone who deletes the only file in a sync folder, or one
     * of its two, is doing the ordinary thing, and refusing it would train the user to keep the
     * opt-in on permanently, which is worse than the case it guards.
     *
     * What this does **not** cover: a partial deletion below the floor on a small side. Deleting
     * three of four files passes. The alternative would refuse ordinary deletions of a handful of
     * renamed files, and the guards above (fail-closed scans, the empty-source check) are what
     * remove the plausible cause.
     */
    fun requirePlausiblePlan(
        side: String,
        deleted: Int,
        surviving: Int,
        allowMassDeletion: Boolean,
        maxAbsoluteDeletions: Int = DEFAULT_MIN_ABSOLUTE_DELETIONS,
        maxFraction: Double = DEFAULT_MAX_DELETION_FRACTION,
    ) {
        if (allowMassDeletion || deleted == 0) return
        val total = deleted + surviving
        val fraction = if (total == 0) 0.0 else deleted.toDouble() / total
        val emptiesTheSide = surviving == 0 && deleted > 1
        val wipesMostOfALargeSide = deleted >= maxAbsoluteDeletions && fraction > maxFraction
        if (!emptiesTheSide && !wipesMostOfALargeSide) return
        val planned = if (emptiesTheSide) {
            "all $deleted files on the $side side"
        } else {
            "$deleted of $total files on the $side side (${(fraction * 100).toInt()}%)"
        }
        throw DeletionSafetyException(
            "refusing to delete $planned: this looks like an accidental or incomplete scan. " +
                "Re-run with mass deletion allowed for this pair if it is intended.",
        )
    }
}
