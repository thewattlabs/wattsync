package wattsync.core.sync

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import wattsync.core.log.FileRunRecordStore
import wattsync.core.log.FileTransferLogStore
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferResult
import wattsync.core.state.FileChangeCursorStore
import wattsync.core.state.FileState
import wattsync.core.state.FileSyncStateStore
import wattsync.core.state.PairSide

class PairHistoryTest {

    private lateinit var dir: File
    private lateinit var stateStore: FileSyncStateStore
    private lateinit var logStore: FileTransferLogStore
    private lateinit var runRecordStore: FileRunRecordStore
    private lateinit var runLock: PairRunLock
    private lateinit var cursors: FileChangeCursorStore

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-history-test").toFile()
        stateStore = FileSyncStateStore(File(dir, "sync-state.json"))
        logStore = FileTransferLogStore(File(dir, "transfer-log.jsonl"))
        runRecordStore = FileRunRecordStore(File(dir, "run-records.json"))
        runLock = PairRunLock(File(dir, "locks"))
        cursors = FileChangeCursorStore(File(dir, "change-cursors.json"))
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val sourceState = FileState(true, "hash-a", 10, 1000L)
    private val targetState = FileState(true, "hash-a", 10, null)

    private fun entry(pairId: String, path: String) = TransferLogEntry(
        syncPairId = pairId,
        timestamp = Clock.System.now(),
        direction = TransferDirection.UPLOAD,
        relativePath = path,
        sizeBytes = 10,
        plaintextSha256 = "hash-$path",
        ciphertextSha256 = null,
        result = TransferResult.SUCCESS,
        errorMessage = null,
        durationMillis = 1,
    )

    private fun runRecord(pairId: String, id: String): RunRecord {
        val started = Clock.System.now()
        return RunRecord(
            id = id,
            syncPairId = pairId,
            syncPairName = "pair $pairId",
            startedAt = started,
            finishedAt = started,
            status = RunStatus.SUCCESS,
        )
    }

    private suspend fun record(pairId: String, path: String) {
        stateStore.put(pairId, path, sourceState, targetState)
        logStore.append(entry(pairId, path))
        runRecordStore.append(runRecord(pairId, "run-$pairId-$path"))
    }

    private suspend fun clear(pairId: String) =
        PairHistory.clear(pairId, runLock, stateStore, logStore, runRecordStore, cursors)

    /**
     * A cleared pair starts again from nothing, its change-log position included.
     *
     * Leaving a cursor behind would make the next run incremental against a baseline that no longer exists: it would
     * decide from a handful of changes instead of reconciling the two trees, which is the one thing clearing history is
     * for.
     */
    @Test
    fun clearingAlsoForgetsWhereThePairStoodInEachChangeLog() = runTest {
        cursors.put("pair-1", PairSide.SOURCE, "proton-3")
        cursors.put("pair-1", PairSide.TARGET, "local-1")
        cursors.put("pair-2", PairSide.SOURCE, "proton-9")

        clear("pair-1")

        assertEquals(null, cursors.cursor("pair-1", PairSide.SOURCE))
        assertEquals(null, cursors.cursor("pair-1", PairSide.TARGET))
        assertEquals("proton-9", cursors.cursor("pair-2", PairSide.SOURCE), "another pair keeps its position")
    }

    @Test
    fun clearingForgetsAllThreeRecordsOfOnePairOnly() = runTest {
        record("pair-1", "a.txt")
        record("pair-2", "b.txt")

        clear("pair-1")

        assertTrue(stateStore.allForPair("pair-1").isEmpty())
        assertEquals(0, logStore.entriesForPair("pair-1").size)
        assertEquals(0, runRecordStore.runsForPair("pair-1").size)
        assertEquals(setOf("b.txt"), stateStore.allForPair("pair-2").keys)
        assertEquals(listOf("b.txt"), logStore.entriesForPair("pair-2").map { it.relativePath })
        assertEquals(1, runRecordStore.runsForPair("pair-2").size)
    }

    @Test
    fun theDashboardLosesTheClearedPairsRunsOnDisk() = runTest {
        record("pair-1", "a.txt")
        record("pair-2", "b.txt")

        clear("pair-1")

        val reloaded = FileRunRecordStore(File(dir, "run-records.json"))
        assertEquals(emptyList(), reloaded.runsForPair("pair-1"))
        assertEquals(listOf("pair-2"), reloaded.recentRuns().map { it.syncPairId })
    }

    @Test
    fun aRunningPairIsNotClearedFromUnderItself() = runTest {
        record("pair-1", "a.txt")

        val failure = try {
            runLock.withPairLock("pair-1") {
                clear("pair-1")
            }
            null
        } catch (e: RunAlreadyInProgressException) {
            e
        }

        assertNotNull(failure, "clearing a pair whose run holds the lock must be refused")
        assertEquals("pair-1", failure.pairId)
        assertEquals(setOf("a.txt"), stateStore.allForPair("pair-1").keys)
        assertEquals(1, logStore.entriesForPair("pair-1").size)
        assertEquals(1, runRecordStore.runsForPair("pair-1").size)
    }

    @Test
    fun anotherPairsRunDoesNotBlockTheClear() = runTest {
        record("pair-2", "b.txt")

        val result = runLock.withPairLock("pair-1") {
            clear("pair-2")
            stateStore.allForPair("pair-2").keys
        }

        assertEquals(emptySet(), result)
    }

    @Test
    fun theLockIsFreeAgainAfterAClear() = runTest {
        clear("pair-1")

        val value = runLock.withPairLock("pair-1") { "acquired" }

        assertEquals("acquired", value)
    }

    @Test
    fun theNextRunSeesNoBaselineAtAll() = runTest {
        record("pair-1", "a.txt")

        clear("pair-1")

        val reloaded = FileSyncStateStore(File(dir, "sync-state.json"))
        assertTrue(reloaded.allForPair("pair-1").isEmpty())
    }
}
