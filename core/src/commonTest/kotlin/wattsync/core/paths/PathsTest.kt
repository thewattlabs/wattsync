package wattsync.core.paths

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PathsTest {

    @Test
    fun normalizeCollapsesSeparatorsAndDots() {
        assertEquals("a/b", Paths.normalize("a//b/"))
        assertEquals("a/b", Paths.normalize("/a/b"))
        assertEquals("a/b", Paths.normalize("a/./b"))
        assertEquals("", Paths.normalize(""))
        assertEquals("", Paths.normalize("/"))
    }

    @Test
    fun normalizeRejectsParentTraversal() {
        assertFailsWith<IllegalArgumentException> { Paths.normalize("..") }
        assertFailsWith<IllegalArgumentException> { Paths.normalize("a/../b") }
    }

    @Test
    fun joinCombinesParts() {
        assertEquals("a/b", Paths.join("a", "b"))
        assertEquals("a", Paths.join("", "a"))
        assertEquals("a", Paths.join("a", ""))
        assertEquals("a/b/c", Paths.join("a/", "/b", "c"))
    }

    @Test
    fun parentAndName() {
        assertEquals("a/b", Paths.parent("a/b/c"))
        assertEquals("", Paths.parent("a"))
        assertEquals("", Paths.parent(""))
        assertEquals("c", Paths.name("a/b/c"))
        assertEquals("a", Paths.name("a"))
    }

    @Test
    fun percentEncodeSegmentEncodesSpecialCharacters() {
        assertEquals("my%20file.txt", Paths.percentEncodeSegment("my file.txt"))
        assertEquals("plain-name_1.2~", Paths.percentEncodeSegment("plain-name_1.2~"))
        assertEquals("%C3%A4", Paths.percentEncodeSegment("ä"))
    }

    @Test
    fun percentDecodeReversesEncoding() {
        assertEquals("my file.txt", Paths.percentDecode("my%20file.txt"))
        assertEquals("ä", Paths.percentDecode("%C3%A4"))
        assertEquals("a+b", Paths.percentDecode("a+b"))
        assertEquals("100%", Paths.percentDecode("100%25"))
        assertEquals("trailing%", Paths.percentDecode("trailing%"))
    }

    @Test
    fun percentRoundtrip() {
        val original = "dir with spaces/Äpfel & Co/100%.txt"
        val encoded = original.split('/').joinToString("/") { Paths.percentEncodeSegment(it) }
        val decoded = encoded.split('/').joinToString("/") { Paths.percentDecode(it) }
        assertEquals(original, decoded)
    }

    @Test
    fun conflictPathInsertsSuffixBeforeExtension() {
        assertEquals("report.conflict-123.pdf", Paths.conflictPath("report.pdf", "123"))
        assertEquals("docs/report.conflict-123.pdf", Paths.conflictPath("docs/report.pdf", "123"))
        assertEquals("README.conflict-123", Paths.conflictPath("README", "123"))
    }
}
