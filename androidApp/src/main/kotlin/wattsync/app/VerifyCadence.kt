package wattsync.app

/**
 * How often a pair checks itself, as the editor offers it.
 *
 * Two periods rather than a number of days: the row is a decision about a habit, and "monthly" is the one people pick
 * for a backup they do not think about. A pair that has never chosen keeps its stored `verifyDepth`, so a scheduled
 * check runs at the depth the user last picked by hand.
 */
enum class VerifyCadence(val days: Long?) {
    OFF(null),
    WEEKLY(7),
    MONTHLY(30),
    ;

    companion object {
        fun of(days: Long?): VerifyCadence = when {
            days == null -> OFF
            days <= WEEKLY.days!! -> WEEKLY
            else -> MONTHLY
        }
    }
}
