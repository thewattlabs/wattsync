package wattsync.core.persist

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AtomicFileTest {

    private lateinit var dir: File

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-atomic-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun createsMissingParentDirectories() {
        val file = File(dir, "nested/deeper/state.json")

        writeAtomically(file, "{}")

        assertTrue(file.isFile)
        assertEquals("{}", file.readText())
    }

    @Test
    fun replacesExistingContentCompletely() {
        val file = File(dir, "state.json")
        writeAtomically(file, """{"pairs":{"pair-1":{"a.txt":{"source":{"exists":true}}}}}""")

        writeAtomically(file, """{"pairs":{}}""")

        assertEquals("""{"pairs":{}}""", file.readText())
    }

    @Test
    fun replacesShorterContentWithLonger() {
        val file = File(dir, "state.json")
        writeAtomically(file, "{}")

        writeAtomically(file, "x".repeat(64 * 1024))

        assertEquals(64 * 1024, file.readText().length)
    }

    @Test
    fun leavesNoTemporaryFileBehind() {
        val file = File(dir, "state.json")

        writeAtomically(file, "first")
        writeAtomically(file, "second")

        val leftovers = dir.listFiles().orEmpty().map { it.name }.filter { it != "state.json" }
        assertEquals(emptyList(), leftovers)
    }

    @Test
    fun everyReplaceLeavesReadableContentBehind() {
        val file = File(dir, "state.json")

        repeat(50) { index ->
            val content = """{"index":$index,"padding":"${"x".repeat(index * 10)}"}"""
            writeAtomically(file, content)
            assertEquals(content, file.readText(), "replace #$index left different content")
        }
    }

    @Test
    fun doesNotTouchAnAbsentFileUntilItIsWritten() {
        val file = File(dir, "state.json")

        assertFalse(file.exists())
        writeAtomically(file, "{}")
        assertTrue(file.exists())
    }
}
