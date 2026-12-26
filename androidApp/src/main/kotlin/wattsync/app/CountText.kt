package wattsync.app

import wattsync.core.log.RunKind
import wattsync.core.log.RunRecord

/**
 * A line of counts, as a resource and its arguments.
 *
 * It exists so the wording is chosen once, in a file with no Compose in it, and so a test can compare the choice
 * instead of a device deciding it: a check that printed a copy count was a bug of exactly that kind.
 */
data class CountText(val resId: Int, val args: List<Any>)

/** Whether this record is an integrity check, which is a different question from whether it found anything. */
val RunRecord.isCheck: Boolean get() = kind == RunKind.VERIFY

/**
 * What a run in progress has done, in the words its kind uses.
 *
 * `failed` is the whole of a check's disagreement count: the engine logs `FAILED` for a mismatch, a missing file and a
 * wrong digest, and `PARTIAL` for a file it could not decide about, so "differ" here means "differs", not "trouble".
 */
fun progressCountText(progress: RunProgress): CountText = when (progress.mode) {
    RunKind.TRANSFER -> CountText(
        R.string.pairs_progress_counts,
        listOf(progress.copied, progress.deleted, progress.failed),
    )
    RunKind.VERIFY -> CountText(
        R.string.verify_progress_counts,
        listOf(progress.checked, progress.failed),
    )
}

/**
 * How far the band has moved: what the run has done so far.
 *
 * Not a proportion, because a run has no total to divide by before it starts — and a check's `checked` is the only one
 * of these that moves at all during a pass.
 */
fun progressCount(progress: RunProgress): Int = when (progress.mode) {
    RunKind.TRANSFER -> progress.copied + progress.deleted + progress.failed
    RunKind.VERIFY -> progress.checked
}

/** What a finished run did, in the words its kind uses. */
fun runCountText(record: RunRecord): CountText = if (record.isCheck) {
    CountText(R.string.dash_verify_counts, listOf(record.checkedFiles, record.mismatchedFiles))
} else {
    CountText(
        R.string.dash_run_counts,
        listOf(
            record.uploadedFiles + record.downloadedFiles,
            record.skippedFiles,
            record.deletedFiles,
            record.failedFiles,
        ),
    )
}
