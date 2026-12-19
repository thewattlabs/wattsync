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
        if (deleted >= maxAbsoluteDeletions && (surviving == 0 || fraction > maxFraction)) {
            throw DeletionSafetyException(
                "refusing to delete $deleted of $total files on the $side side " +
                    "(${(fraction * 100).toInt()}%): this looks like an accidental or incomplete scan. " +
                    "Re-run with mass deletion allowed for this pair if it is intended.",
            )
        }
    }
}
