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
}
