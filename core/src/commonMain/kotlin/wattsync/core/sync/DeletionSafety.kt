package wattsync.core.sync

import wattsync.core.spi.BackendException

class DeletionSafetyException(message: String) : BackendException(message)

object DeletionSafety {

    const val DEFAULT_MIN_ABSOLUTE_DELETIONS = 5
    const val DEFAULT_MAX_DELETION_FRACTION = 0.25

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
