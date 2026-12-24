package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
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
    fun aFreshProgressStartsWithNothingDone() {
        val progress = RunProgress("pair")
        assertEquals(0, progress.copied)
        assertEquals(0, progress.deleted)
        assertEquals(0, progress.conflicts)
        assertEquals(0, progress.failed)
        assertNull(progress.currentPath)
    }
}
