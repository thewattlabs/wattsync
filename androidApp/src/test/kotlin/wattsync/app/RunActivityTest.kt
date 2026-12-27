package wattsync.app

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import wattsync.core.log.RunKind
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferResult

/**
 * What is running, whoever started it.
 *
 * A scheduled run and a manual one reach the same screens through this object, so these are the properties the screens
 * rely on: one entry per pair, counters that belong to their own pair, and nothing left behind when a run ends.
 */
class RunActivityTest {

    @AfterTest
    fun tearDown() {
        RunActivity.active.keys.toList().forEach { pairId -> RunActivity.end(pairId) }
        RunActivity.listener = null
    }

    private fun entry(
        pairId: String = "pair-1",
        direction: TransferDirection = TransferDirection.UPLOAD,
        result: TransferResult = TransferResult.SUCCESS,
        path: String = "photos/a.jpg",
        size: Long = 10,
    ) = TransferLogEntry(
        syncPairId = pairId,
        timestamp = Instant.fromEpochMilliseconds(0),
        direction = direction,
        relativePath = path,
        sizeBytes = size,
        plaintextSha256 = null,
        ciphertextSha256 = null,
        result = result,
        errorMessage = null,
        durationMillis = 1,
    )

    @Test
    fun beginPublishesWhatIsRunningAndAFreshCount() {
        RunActivity.begin("pair-1", RunKind.VERIFY, RunOwner.SCHEDULED)

        val run = RunActivity.active["pair-1"]
        assertEquals(RunKind.VERIFY, run?.mode)
        assertEquals(RunOwner.SCHEDULED, run?.owner)
        assertEquals(0, RunActivity.progress["pair-1"]?.checked)
    }

    @Test
    fun aFinishedFileAdvancesOnlyItsOwnPair() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)
        RunActivity.begin("pair-2", RunKind.TRANSFER, RunOwner.SCHEDULED)

        RunActivity.record(entry(pairId = "pair-1"))

        assertEquals(1, RunActivity.progress["pair-1"]?.copied)
        assertEquals(0, RunActivity.progress["pair-2"]?.copied)
    }

    @Test
    fun aCheckCountsCheckedFilesAndNotCopies() {
        RunActivity.begin("pair-1", RunKind.VERIFY, RunOwner.MANUAL)

        RunActivity.record(entry(direction = TransferDirection.VERIFY))
        RunActivity.record(entry(direction = TransferDirection.VERIFY, result = TransferResult.FAILED))

        val progress = RunActivity.progress["pair-1"]
        assertEquals(2, progress?.checked)
        assertEquals(1, progress?.failed)
        assertEquals(0, progress?.copied)
    }

    @Test
    fun aFileInFlightIsNamedBeforeItIsDone() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.SCHEDULED)

        RunActivity.fileStarted("pair-1", "holiday/2024-07.mkv", 3_221_225_472L)

        assertEquals("holiday/2024-07.mkv", RunActivity.progress["pair-1"]?.currentPath)
        assertEquals(3_221_225_472L, RunActivity.progress["pair-1"]?.currentBytes)
    }

    @Test
    fun aStreamedFileReportsHowFarItHasGot() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)
        RunActivity.fileStarted("pair-1", "big.mkv", 1_000L)

        RunActivity.fileProgress("pair-1", 250L, 1_000L)

        val progress = RunActivity.progress["pair-1"]
        assertEquals(250L, progress?.bytesRead)
        assertEquals(1_000L, progress?.bytesTotal)
        assertEquals(0.25f, fileFraction(progress!!))
    }

    @Test
    fun aReportedFileKeepsItsSizeOnceItLands() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)
        RunActivity.fileStarted("pair-1", "a.jpg", null)

        RunActivity.record(entry(path = "a.jpg", size = 42))

        assertEquals("a.jpg", RunActivity.progress["pair-1"]?.currentPath)
        assertEquals(42L, RunActivity.progress["pair-1"]?.currentBytes)
    }

    @Test
    fun aListenerHearsEveryEntryOnce() {
        val heard = mutableListOf<TransferLogEntry>()
        RunActivity.listener = { entry -> heard.add(entry) }
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)

        RunActivity.record(entry(path = "a.jpg"))
        RunActivity.record(entry(path = "b.jpg"))

        assertEquals(listOf("a.jpg", "b.jpg"), heard.map { it.relativePath })
    }

    @Test
    fun aListenerInstalledMidRunHearsOnlyWhatComesAfterIt() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)
        RunActivity.record(entry(path = "before.jpg"))
        val heard = mutableListOf<String>()
        RunActivity.listener = { entry -> heard.add(entry.relativePath) }

        RunActivity.record(entry(path = "after.jpg"))

        assertEquals(listOf("after.jpg"), heard, "a live list is a view of the truth, not the truth itself")
    }

    @Test
    fun anEntryForAPairThatIsNotRunningIsOnlyShown() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)
        val heard = mutableListOf<String>()
        RunActivity.listener = { entry -> heard.add(entry.relativePath) }

        RunActivity.record(entry(pairId = "pair-unknown", path = "orphan.jpg"))

        assertNull(RunActivity.progress["pair-unknown"])
        assertEquals(listOf("orphan.jpg"), heard)
    }

    @Test
    fun endLeavesNothingBehind() {
        RunActivity.begin("pair-1", RunKind.VERIFY, RunOwner.SCHEDULED)
        RunActivity.record(entry(direction = TransferDirection.VERIFY))

        RunActivity.end("pair-1")

        assertNull(RunActivity.active["pair-1"])
        assertNull(RunActivity.progress["pair-1"])
        assertTrue(RunActivity.active.isEmpty())
    }

    @Test
    fun bytesForAFileNobodyStartedAreIgnored() {
        RunActivity.begin("pair-1", RunKind.TRANSFER, RunOwner.MANUAL)

        RunActivity.fileProgress("pair-1", 10L, 100L)

        assertEquals(0L, RunActivity.progress["pair-1"]?.bytesRead, "no path in flight means nowhere to put the bytes")
    }

    @Test
    fun aFileReportForAPairThatIsNotRunningIsIgnored() {
        RunActivity.fileStarted("pair-1", "a.jpg", 1)

        assertNull(RunActivity.progress["pair-1"])
    }
}
