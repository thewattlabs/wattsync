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
import wattsync.core.log.FileTransferLogStore
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferResult
import wattsync.core.state.FileState
import wattsync.core.state.FileSyncStateStore

class PairHistoryTest {

    private lateinit var dir: File
    private lateinit var stateStore: FileSyncStateStore
    private lateinit var logStore: FileTransferLogStore
    private lateinit var runLock: PairRunLock

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-history-test").toFile()
        stateStore = FileSyncStateStore(File(dir, "sync-state.json"))
        logStore = FileTransferLogStore(File(dir, "transfer-log.jsonl"))
        runLock = PairRunLock(File(dir, "locks"))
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

    private suspend fun record(pairId: String, path: String) {
        stateStore.put(pairId, path, sourceState, targetState)
        logStore.append(entry(pairId, path))
    }

    @Test
    fun clearingForgetsBothHalvesOfOnePairOnly() = runTest {
        record("pair-1", "a.txt")
        record("pair-2", "b.txt")

        PairHistory.clear("pair-1", runLock, stateStore, logStore)

        assertTrue(stateStore.allForPair("pair-1").isEmpty())
        assertEquals(0, logStore.entriesForPair("pair-1").size)
        assertEquals(setOf("b.txt"), stateStore.allForPair("pair-2").keys)
        assertEquals(listOf("b.txt"), logStore.entriesForPair("pair-2").map { it.relativePath })
    }

    @Test
    fun aRunningPairIsNotClearedFromUnderItself() = runTest {
        record("pair-1", "a.txt")

        val failure = try {
            runLock.withPairLock("pair-1") {
                PairHistory.clear("pair-1", runLock, stateStore, logStore)
            }
            null
        } catch (e: RunAlreadyInProgressException) {
            e
        }

        assertNotNull(failure, "clearing a pair whose run holds the lock must be refused")
        assertEquals("pair-1", failure.pairId)
        assertEquals(setOf("a.txt"), stateStore.allForPair("pair-1").keys)
        assertEquals(1, logStore.entriesForPair("pair-1").size)
    }

    @Test
    fun anotherPairsRunDoesNotBlockTheClear() = runTest {
        record("pair-2", "b.txt")

        val result = runLock.withPairLock("pair-1") {
            PairHistory.clear("pair-2", runLock, stateStore, logStore)
            stateStore.allForPair("pair-2").keys
        }

        assertEquals(emptySet(), result)
    }

    @Test
    fun theLockIsFreeAgainAfterAClear() = runTest {
        PairHistory.clear("pair-1", runLock, stateStore, logStore)

        val value = runLock.withPairLock("pair-1") { "acquired" }

        assertEquals("acquired", value)
    }

    @Test
    fun theNextRunSeesNoBaselineAtAll() = runTest {
        record("pair-1", "a.txt")

        PairHistory.clear("pair-1", runLock, stateStore, logStore)

        val reloaded = FileSyncStateStore(File(dir, "sync-state.json"))
        assertTrue(reloaded.allForPair("pair-1").isEmpty())
    }
}
