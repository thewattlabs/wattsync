package wattsync.core.log

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class FileRunRecordStoreTest {

    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var store: FileRunRecordStore

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-run-records-test").toFile()
        file = File(dir, "nested/run-records.json")
        store = FileRunRecordStore(file)
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun record(
        id: String,
        pairId: String = "pair-1",
        startedSecondsAgo: Long = 0,
        status: RunStatus = RunStatus.SUCCESS,
        uploadedBytes: Long = 0,
    ): RunRecord {
        val started = Clock.System.now() - startedSecondsAgo.seconds
        return RunRecord(
            id = id,
            syncPairId = pairId,
            syncPairName = "pair $pairId",
            startedAt = started,
            finishedAt = started + 2.seconds,
            status = status,
            scannedFiles = 3,
            uploadedFiles = 1,
            failedFiles = if (status == RunStatus.PARTIAL) 1 else 0,
            uploadedBytes = uploadedBytes,
        )
    }

    @Test
    fun appendsAndListsNewestFirst() = runTest {
        store.append(record("old", startedSecondsAgo = 60))
        store.append(record("new", startedSecondsAgo = 1))

        assertEquals(listOf("new", "old"), store.recentRuns().map { it.id })
    }

    @Test
    fun keepsEveryFieldThroughTheFile() = runTest {
        store.append(record("run-1", status = RunStatus.PARTIAL, uploadedBytes = 4096))

        val reloaded = FileRunRecordStore(file).recentRuns().single()

        assertEquals(RunStatus.PARTIAL, reloaded.status)
        assertEquals("pair pair-1", reloaded.syncPairName)
        assertEquals(3, reloaded.scannedFiles)
        assertEquals(1, reloaded.failedFiles)
        assertEquals(4096L, reloaded.uploadedBytes)
        assertEquals(2000L, reloaded.durationMillis)
    }

    @Test
    fun dropsTheOldestRecordsBeyondTheLimit() = runTest {
        val capped = FileRunRecordStore(file, maxRecords = 3)
        repeat(5) { index -> capped.append(record("run-$index", startedSecondsAgo = 100L - index)) }

        val kept = capped.recentRuns(limit = 10)

        assertEquals(listOf("run-4", "run-3", "run-2"), kept.map { it.id })
    }

    @Test
    fun filtersByPair() = runTest {
        store.append(record("a", pairId = "pair-1"))
        store.append(record("b", pairId = "pair-2"))

        assertEquals(listOf("a"), store.runsForPair("pair-1").map { it.id })
        assertEquals(listOf("b"), store.runsForPair("pair-2").map { it.id })
    }

    @Test
    fun clearForPairKeepsTheOtherPairs() = runTest {
        store.append(record("a", pairId = "pair-1"))
        store.append(record("b", pairId = "pair-2"))

        store.clearForPair("pair-1")

        assertEquals(emptyList(), store.runsForPair("pair-1"))
        assertEquals(listOf("b"), FileRunRecordStore(file).recentRuns().map { it.id })
    }

    @Test
    fun aCorruptFileYieldsNoRunsAndStaysWritable() = runTest {
        file.parentFile?.mkdirs()
        file.writeText("{not json")

        assertEquals(emptyList(), store.recentRuns())

        store.append(record("after"))

        assertEquals(listOf("after"), FileRunRecordStore(file).recentRuns().map { it.id })
    }

    @Test
    fun savingLeavesNoTemporaryFileBehind() = runTest {
        store.append(record("run-1"))
        store.clearForPair("pair-1")

        val leftovers = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()

        assertTrue(leftovers.isEmpty(), "temporary files left behind: $leftovers")
    }

    @Test
    fun inMemoryStoreHasTheSameSemantics() = runTest {
        val memory = InMemoryRunRecordStore()
        memory.append(record("old", startedSecondsAgo = 60))
        memory.append(record("new", startedSecondsAgo = 1))
        memory.append(record("other", pairId = "pair-2", startedSecondsAgo = 30))

        assertEquals(listOf("new", "other", "old"), memory.recentRuns().map { it.id })
        assertEquals(listOf("new", "old"), memory.runsForPair("pair-1").map { it.id })

        memory.clearForPair("pair-1")

        assertEquals(listOf("other"), memory.recentRuns().map { it.id })
    }
}
