package wattsync.app.ui

import wattsync.app.R
import wattsync.core.log.RunStatus

/**
 * The six phrases of `DESIGN.md` §4.3, and the one place they are chosen.
 *
 * A screen that decides for itself whether a pair is "Failed" or "Never run" is how the same pair came to read three
 * different ways in three places. Colour, dot and word all come from this value, so a status can never be a colour
 * alone.
 */
enum class StatusPhrase {
    SUCCEEDED,
    PARTLY_SUCCEEDED,
    FAILED,
    RUNNING,
    CHECKING,
    PAUSED,
    NEVER_RUN,
}

fun StatusPhrase.labelRes(): Int = when (this) {
    StatusPhrase.SUCCEEDED -> R.string.status_success
    StatusPhrase.PARTLY_SUCCEEDED -> R.string.status_partial
    StatusPhrase.FAILED -> R.string.status_failed
    StatusPhrase.RUNNING -> R.string.status_running
    StatusPhrase.CHECKING -> R.string.status_checking
    StatusPhrase.PAUSED -> R.string.status_paused
    StatusPhrase.NEVER_RUN -> R.string.status_never_run
}

/**
 * What a pair's status is, from what the app knows about it.
 *
 * The order is the one a person reads it in: a run in progress outranks everything, a paused pair says so instead of
 * its last result (it is not going to add another), and a pair that has never run is `Never run` rather than a success
 * nobody had.
 *
 * A check is a run in progress that moves nothing, so it gets its own word rather than sharing `Running`: the pill is
 * where a person looks to find out what the app is doing to their files, and "checking" is the answer that says the
 * target is being read and not written.
 */
fun pairStatusPhrase(
    running: Boolean,
    enabled: Boolean,
    hasSchedule: Boolean,
    lastRun: RunStatus?,
    verifying: Boolean = false,
): StatusPhrase = when {
    verifying -> StatusPhrase.CHECKING
    running -> StatusPhrase.RUNNING
    hasSchedule && !enabled -> StatusPhrase.PAUSED
    lastRun == null -> StatusPhrase.NEVER_RUN
    lastRun == RunStatus.SUCCESS -> StatusPhrase.SUCCEEDED
    lastRun == RunStatus.PARTIAL -> StatusPhrase.PARTLY_SUCCEEDED
    else -> StatusPhrase.FAILED
}

/** The same phrase for a finished run, which has no running or paused state of its own. */
fun runStatusPhrase(status: RunStatus): StatusPhrase = when (status) {
    RunStatus.SUCCESS -> StatusPhrase.SUCCEEDED
    RunStatus.PARTIAL -> StatusPhrase.PARTLY_SUCCEEDED
    RunStatus.FAILED -> StatusPhrase.FAILED
}
