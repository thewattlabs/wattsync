package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals

class FormattingTest {
    @Test
    fun smallValuesStayInBytes() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1023 B", formatBytes(1023))
        assertEquals("-1 B", formatBytes(-1))
    }

    @Test
    fun largerValuesUseBinaryUnits() {
        assertEquals("1.0 KiB", formatBytes(1024))
        assertEquals("1.5 KiB", formatBytes(1536))
        assertEquals("1023.0 KiB", formatBytes(1023 * 1024L))
        assertEquals("1.0 MiB", formatBytes(1024L * 1024))
        assertEquals("1.0 GiB", formatBytes(1024L * 1024 * 1024))
        assertEquals("2.5 TiB", formatBytes(1024L * 1024 * 1024 * 1024 * 5 / 2))
    }

    @Test
    fun valuesBeyondTheLargestUnitKeepGrowingTheNumber() {
        assertEquals("3.0 TiB", formatBytes(1024L * 1024 * 1024 * 1024 * 3))
        assertEquals("1024.0 TiB", formatBytes(1024L * 1024 * 1024 * 1024 * 1024))
    }

    @Test
    fun aShortPathIsLeftAlone() {
        val path = "Photos/2024/holiday.jpg"
        assertEquals(path, middleEllipsize(path))
    }

    @Test
    fun aLongPathKeepsItsEndAndDropsItsMiddle() {
        val path = "a-very-long-folder-name/nested/deeper/still/holiday-photo.jpg"
        val elided = middleEllipsize(path)
        assertEquals(LOG_PATH_CHARS, elided.length)
        assertEquals(true, elided.startsWith("a-very-long-folder-n"))
        assertEquals(true, elided.endsWith("holiday-photo.jpg"))
        assertEquals(true, elided.contains("\u2026"))
    }

    @Test
    fun theElidedLengthIsWhatTheRowAsksFor() {
        val path = "one/two/three/four/five/six/seven/eight/nine/ten/eleven/twelve.jpg"
        assertEquals(30, middleEllipsize(path, limit = 30).length)
        assertEquals(12, middleEllipsize(path, limit = 12).length)
    }
}
