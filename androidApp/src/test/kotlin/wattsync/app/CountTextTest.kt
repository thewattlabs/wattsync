package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import wattsync.core.log.RunKind
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus

/**
 * Which counts a run reports, chosen in one place instead of in a composable.
 *
 * The bug these pin is a check that printed a copy count: the numbers existed, the fields did not match the kind, and
 * nothing compared them because the choice lived inside a `@Composable`.
 */
class CountTextTest {

    private fun progress(
        mode: RunKind,
        copied: Int = 0,
        deleted: Int = 0,
        failed: Int = 0,
        checked: Int = 0,
    ) = RunProgress(
        pairId = "pair",
        mode = mode,
        copied = copied,
        deleted = deleted,
        failed = failed,
        checked = checked,
    )

    private fun record(
        kind: RunKind,
        checkedFiles: Int = 0,
        mismatchedFiles: Int = 0,
        unknownFiles: Int = 0,
    ) = RunRecord(
        id = "run-1",
        syncPairId = "pair",
        syncPairName = "Photos",
        startedAt = Instant.fromEpochMilliseconds(0),
        finishedAt = Instant.fromEpochMilliseconds(1_000),
        status = RunStatus.SUCCESS,
        checkedFiles = checkedFiles,
        mismatchedFiles = mismatchedFiles,
        unknownFiles = unknownFiles,
        kind = kind,
    )

    @Test
    fun aCheckInProgressCountsWhatItChecked() {
        val text = progressCountText(progress(RunKind.VERIFY, checked = 12, failed = 1))

        assertEquals(R.string.verify_progress_counts, text.resId)
        assertEquals(listOf(12, 1), text.args)
    }

    @Test
    fun aTransferInProgressKeepsTheCountsItHad() {
        val text = progressCountText(progress(RunKind.TRANSFER, copied = 3, deleted = 1, failed = 2))

        assertEquals(R.string.pairs_progress_counts, text.resId)
        assertEquals(listOf(3, 1, 2), text.args)
    }

    @Test
    fun theTwoKindsNeverShareALine() {
        assertNotEquals(
            progressCountText(progress(RunKind.TRANSFER)),
            progressCountText(progress(RunKind.VERIFY)),
        )
    }

    @Test
    fun theBandCountsWhatTheKindActuallyDoes() {
        assertEquals(6, progressCount(progress(RunKind.TRANSFER, copied = 3, deleted = 1, failed = 2)))
        assertEquals(12, progressCount(progress(RunKind.VERIFY, copied = 3, deleted = 1, failed = 2, checked = 12)))
    }

    @Test
    fun aFinishedCheckCountsCheckedAndDiffering() {
        val text = runCountText(record(RunKind.VERIFY, checkedFiles = 40_000, mismatchedFiles = 3))

        assertEquals(R.string.dash_verify_counts, text.resId)
        assertEquals(listOf(40_000, 3), text.args)
    }

    @Test
    fun aFinishedCheckThatCouldNotDecideEveryFileStillReadsAsChecked() {
        val text = runCountText(
            record(RunKind.VERIFY, checkedFiles = 9, mismatchedFiles = 0, unknownFiles = 4),
        )

        assertEquals(R.string.dash_verify_counts, text.resId, "the sheet carries the unknown count, the row does not")
        assertEquals(9, text.args[0])
        assertTrue(text.args.none { it == 4 }, "an undecidable file is not reported as a difference")
    }

    @Test
    fun aFinishedTransferIsUnchanged() {
        val text = runCountText(
            RunRecord(
                id = "run-2",
                syncPairId = "pair",
                syncPairName = "Photos",
                startedAt = Instant.fromEpochMilliseconds(0),
                finishedAt = Instant.fromEpochMilliseconds(1_000),
                status = RunStatus.SUCCESS,
                uploadedFiles = 3,
                downloadedFiles = 1,
                skippedFiles = 5,
                deletedFiles = 2,
                failedFiles = 1,
            ),
        )

        assertEquals(R.string.dash_run_counts, text.resId)
        assertEquals(listOf(4, 5, 2, 1), text.args)
    }

    @Test
    fun aRecordKnowsWhetherItIsACheck() {
        assertEquals(true, record(RunKind.VERIFY).isCheck)
        assertEquals(false, record(RunKind.TRANSFER).isCheck)
    }
}
