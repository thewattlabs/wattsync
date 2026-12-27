package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import wattsync.core.log.RunKind
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferResult

class RunProgressTest {

    private fun entry(
        direction: TransferDirection,
        result: TransferResult = TransferResult.SUCCESS,
        path: String = "photos/a.jpg",
    ) = TransferLogEntry(
        syncPairId = "pair",
        timestamp = Instant.fromEpochMilliseconds(0),
        direction = direction,
        relativePath = path,
        sizeBytes = 10,
        plaintextSha256 = null,
        ciphertextSha256 = null,
        result = result,
        errorMessage = null,
        durationMillis = 1,
    )

    @Test
    fun aCopyCountsAsOneAndRecordsThePath() {
        val progress = RunProgress("pair").withEntry(entry(TransferDirection.UPLOAD))
        assertEquals(1, progress.copied)
        assertEquals(0, progress.failed)
        assertEquals("photos/a.jpg", progress.currentPath)
    }

    @Test
    fun downloadsCountAsCopiesToo() {
        val progress = RunProgress("pair")
            .withEntry(entry(TransferDirection.DOWNLOAD))
            .withEntry(entry(TransferDirection.DOWNLOAD))
        assertEquals(2, progress.copied)
    }

    @Test
    fun deletesAreCountedSeparately() {
        val progress = RunProgress("pair").withEntry(entry(TransferDirection.DELETE))
        assertEquals(1, progress.deleted)
        assertEquals(0, progress.copied)
    }

    @Test
    fun aFailedTransferIsCountedAsAFailureAndNotAsACopy() {
        val progress = RunProgress("pair")
            .withEntry(entry(TransferDirection.UPLOAD, TransferResult.FAILED))
        assertEquals(0, progress.copied)
        assertEquals(1, progress.failed)
    }

    @Test
    fun aConflictIsNeitherACopyNorAFailure() {
        val progress = RunProgress("pair")
            .withEntry(entry(TransferDirection.CONFLICT))
        assertEquals(1, progress.conflicts)
        assertEquals(0, progress.copied)
        assertEquals(0, progress.failed)
    }

    @Test
    fun skipsOnlyMoveThePointer() {
        val progress = RunProgress("pair")
            .withEntry(entry(TransferDirection.SKIP, path = "b.txt"))
        assertEquals(0, progress.copied)
        assertEquals(0, progress.failed)
        assertEquals("b.txt", progress.currentPath)
    }

    @Test
    fun aTransferIsWhatAProgressCountsUnlessItSaysOtherwise() {
        assertEquals(RunKind.TRANSFER, RunProgress("pair").mode)
        assertEquals(RunKind.VERIFY, RunProgress("pair", mode = RunKind.VERIFY).mode)
    }

    @Test
    fun aCheckedFileIsNotACopy() {
        val progress = RunProgress("pair", mode = RunKind.VERIFY)
            .withEntry(entry(TransferDirection.VERIFY, path = "a.jpg"))
            .withEntry(entry(TransferDirection.VERIFY, path = "b.jpg"))

        assertEquals(2, progress.checked)
        assertEquals(0, progress.copied)
        assertEquals(0, progress.deleted)
        assertEquals(0, progress.failed)
        assertEquals("b.jpg", progress.currentPath)
        assertEquals(RunKind.VERIFY, progress.mode, "counting a file does not change what kind of run it is")
    }

    @Test
    fun aCheckThatFoundADifferenceCountsItAsOne() {
        val progress = RunProgress("pair", mode = RunKind.VERIFY)
            .withEntry(entry(TransferDirection.VERIFY, path = "a.jpg"))
            .withEntry(entry(TransferDirection.VERIFY, TransferResult.FAILED, path = "b.jpg"))

        assertEquals(2, progress.checked)
        assertEquals(1, progress.failed)
    }

    @Test
    fun aFinishedFileRecordsItsSizeSoTheLineKeepsIt() {
        val progress = RunProgress("pair").withEntry(entry(TransferDirection.UPLOAD, path = "a.jpg"))

        assertEquals("a.jpg", progress.currentPath)
        assertEquals(10L, progress.currentBytes)
    }

    @Test
    fun aFreshProgressStartsWithNothingDone() {
        val progress = RunProgress("pair")
        assertEquals(0, progress.copied)
        assertEquals(0, progress.deleted)
        assertEquals(0, progress.conflicts)
        assertEquals(0, progress.failed)
        assertNull(progress.currentPath)
    }

    @Test
    fun aFileInFlightGivesTheBandAFraction() {
        val progress = RunProgress("pair", currentPath = "a.mkv", bytesRead = 25, bytesTotal = 100)

        assertEquals(0.25f, fileFraction(progress))
    }

    @Test
    fun aFileOfUnknownSizeLeavesTheBandSweeping() {
        assertNull(fileFraction(RunProgress("pair", currentPath = "a.mkv", bytesRead = 25)))
    }

    @Test
    fun aZeroLengthFileIsNotADivisionByNothing() {
        assertNull(fileFraction(RunProgress("pair", currentPath = "empty.txt", bytesTotal = 0)))
    }

    @Test
    fun aFinishedFileRecordsItsWholeSize() {
        val progress = RunProgress("pair").withEntry(entry(TransferDirection.UPLOAD, path = "a.jpg"))

        assertEquals(10L, progress.bytesRead)
        assertEquals(10L, progress.bytesTotal)
        assertEquals(1f, fileFraction(progress))
    }
}
