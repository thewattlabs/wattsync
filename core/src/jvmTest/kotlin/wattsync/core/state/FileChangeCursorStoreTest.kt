package wattsync.core.state

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Cursors on disk: one per pair and side, and still there after the process that wrote them is gone.
 *
 * The store is what makes an incremental run survive a restart, so what is measured here is exactly that — a second
 * instance over the same file (a new process, as far as the store can tell) answers the cursor the first one wrote,
 * forgets only what it was told to, and answers nothing for a pair it never saw.
 */
class FileChangeCursorStoreTest {

    private lateinit var dir: File

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-cursors-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file() = File(dir, "cursors.json")

    @Test
    fun aCursorWrittenByOneInstanceIsReadByTheNext() = runTest {
        val file = file()
        FileChangeCursorStore(file).put("pair-1", PairSide.SOURCE, "event-7")

        val reopened = FileChangeCursorStore(file)

        assertEquals("event-7", reopened.cursor("pair-1", PairSide.SOURCE))
        assertNull(reopened.cursor("pair-1", PairSide.TARGET), "the side that had no cursor has none")
        assertNull(reopened.cursor("pair-2", PairSide.SOURCE), "and neither has a pair that was never seen")
    }

    @Test
    fun twoPairsAndTwoSidesKeepTheirOwnCursors() = runTest {
        val file = file()
        val store = FileChangeCursorStore(file)
        store.put("pair-1", PairSide.SOURCE, "proton-3")
        store.put("pair-1", PairSide.TARGET, "local-1")
        store.put("pair-2", PairSide.SOURCE, "proton-9")

        val reopened = FileChangeCursorStore(file)

        assertEquals("proton-3", reopened.cursor("pair-1", PairSide.SOURCE))
        assertEquals("local-1", reopened.cursor("pair-1", PairSide.TARGET))
        assertEquals("proton-9", reopened.cursor("pair-2", PairSide.SOURCE))
    }

    @Test
    fun forgettingOneCursorLeavesTheOtherSidesAlone() = runTest {
        val file = file()
        val store = FileChangeCursorStore(file)
        store.put("pair-1", PairSide.SOURCE, "proton-3")
        store.put("pair-1", PairSide.TARGET, "local-1")

        store.forget("pair-1", PairSide.SOURCE)

        val reopened = FileChangeCursorStore(file)
        assertNull(reopened.cursor("pair-1", PairSide.SOURCE))
        assertEquals("local-1", reopened.cursor("pair-1", PairSide.TARGET))
    }

    @Test
    fun forgettingAPairLeavesEveryOtherPairAlone() = runTest {
        val file = file()
        val store = FileChangeCursorStore(file)
        store.put("pair-1", PairSide.SOURCE, "proton-3")
        store.put("pair-2", PairSide.SOURCE, "proton-9")

        store.forgetPair("pair-1")

        val reopened = FileChangeCursorStore(file)
        assertNull(reopened.cursor("pair-1", PairSide.SOURCE))
        assertEquals("proton-9", reopened.cursor("pair-2", PairSide.SOURCE))
    }

    @Test
    fun aFileThatCannotBeReadIsAnEmptyStoreRatherThanAFailure() = runTest {
        val file = file()
        file.writeText("{ this is not a cursor file")
        val store = FileChangeCursorStore(file)

        assertNull(store.cursor("pair-1", PairSide.SOURCE), "a corrupt cursor file means a scan, not a failure")

        store.put("pair-1", PairSide.SOURCE, "proton-3")

        assertEquals("proton-3", FileChangeCursorStore(file).cursor("pair-1", PairSide.SOURCE))
        assertTrue(file.readText().contains("proton-3"))
    }
}
