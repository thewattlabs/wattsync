package wattsync.core.state

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileSyncStateStoreTest {

    private lateinit var dir: File
    private lateinit var store: FileSyncStateStore

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-state-test").toFile()
        store = FileSyncStateStore(File(dir, "nested/sync-state.json"))
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val sourceState = FileState(true, "hash-a", 10, 1000L)
    private val targetState = FileState(true, "hash-a", 10, null)

    @Test
    fun putGetRemove() = runTest {
        assertTrue(store.allForPair("pair-1").isEmpty())
        store.put("pair-1", "a.txt", sourceState, targetState)
        store.put("pair-1", "b.txt", sourceState, targetState)
        store.put("pair-2", "c.txt", sourceState, targetState)
        val pair1 = store.allForPair("pair-1")
        assertEquals(setOf("a.txt", "b.txt"), pair1.keys)
        assertEquals(sourceState, pair1["a.txt"]!!.source)
        assertEquals(targetState, pair1["a.txt"]!!.target)
        store.remove("pair-1", "a.txt")
        assertEquals(setOf("b.txt"), store.allForPair("pair-1").keys)
        assertEquals(setOf("c.txt"), store.allForPair("pair-2").keys)
    }

    @Test
    fun persistsAcrossInstances() = runTest {
        store.put("pair-1", "a.txt", sourceState, targetState)
        val reloaded = FileSyncStateStore(File(dir, "nested/sync-state.json"))
        val states = reloaded.allForPair("pair-1")
        assertEquals(1, states.size)
        assertEquals("hash-a", states["a.txt"]!!.source.sha256)
        assertEquals(1000L, states["a.txt"]!!.source.modifiedAtEpochMillis)
    }

    @Test
    fun absentStatesRoundtrip() = runTest {
        store.put("pair-1", "gone.txt", FileState.Absent, targetState)
        val reloaded = FileSyncStateStore(File(dir, "nested/sync-state.json"))
        assertEquals(FileState.Absent, reloaded.allForPair("pair-1")["gone.txt"]!!.source)
    }

    @Test
    fun clearForPairForgetsOnlyThatPair() = runTest {
        store.put("pair-1", "a.txt", sourceState, targetState)
        store.put("pair-1", "b.txt", sourceState, targetState)
        store.put("pair-2", "c.txt", sourceState, targetState)

        store.clearForPair("pair-1")

        assertTrue(store.allForPair("pair-1").isEmpty())
        assertEquals(setOf("c.txt"), store.allForPair("pair-2").keys)
        val reloaded = FileSyncStateStore(File(dir, "nested/sync-state.json"))
        assertTrue(reloaded.allForPair("pair-1").isEmpty())
        assertEquals(setOf("c.txt"), reloaded.allForPair("pair-2").keys)
    }

    @Test
    fun clearForPairOfUnknownPairLeavesTheFileAlone() = runTest {
        store.put("pair-1", "a.txt", sourceState, targetState)
        val file = File(dir, "nested/sync-state.json")
        val before = file.readText()

        store.clearForPair("pair-unknown")

        assertEquals(before, file.readText())
        assertEquals(setOf("a.txt"), store.allForPair("pair-1").keys)
    }
}
