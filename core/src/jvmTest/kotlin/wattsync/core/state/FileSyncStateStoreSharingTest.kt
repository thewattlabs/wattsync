package wattsync.core.state

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Why `AppServices` hands one instance to every caller.
 *
 * A store caches the one file it owns and saves that whole cache back, so a second instance loaded
 * earlier silently drops the writes the first one made. The app used to build separate instances in
 * `AppViewModel` and `PairRunner`; this pins the consequence so a second store over the same file is
 * not reintroduced.
 */
class FileSyncStateStoreSharingTest {

    private lateinit var dir: File

    private val source = FileState(true, "hash-a", 10, 1000L)
    private val target = FileState(true, "hash-a", 10, null)

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-state-sharing").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun aSecondInstanceOverTheSameFileDropsTheFirstOnesWrites() = runTest {
        val file = File(dir, "sync-state.json")
        val runnerSide = FileSyncStateStore(file)
        val uiSide = FileSyncStateStore(file)

        uiSide.allForPair("pair-1")
        runnerSide.put("pair-1", "a.txt", source, target)
        uiSide.put("pair-1", "b.txt", source, target)

        val reloaded = FileSyncStateStore(file).allForPair("pair-1")
        assertEquals(setOf("b.txt"), reloaded.keys)
    }

    @Test
    fun oneSharedInstanceKeepsEveryWrite() = runTest {
        val file = File(dir, "shared-state.json")
        val shared = FileSyncStateStore(file)

        shared.put("pair-1", "a.txt", source, target)
        shared.put("pair-1", "b.txt", source, target)

        assertEquals(setOf("a.txt", "b.txt"), FileSyncStateStore(file).allForPair("pair-1").keys)
    }
}
