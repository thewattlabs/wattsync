package wattsync.core.mega

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MegaNodeMappingTest {

    @Test
    fun fileModificationTimeBecomesMilliseconds() {
        val node = megaNode("a.txt", isDirectory = false, sizeBytes = 12, modificationTimeSeconds = 1_700_000_000)

        assertEquals(1_700_000_000_000, node.modifiedAtEpochMillis)
        assertEquals(12L, node.sizeBytes)
    }

    @Test
    fun folderHasNoModificationTimeAndNoSize() {
        val node = megaNode("photos", isDirectory = true, sizeBytes = 4096, modificationTimeSeconds = 1_700_000_000)

        assertNull(node.modifiedAtEpochMillis)
        assertEquals(0L, node.sizeBytes)
    }

    @Test
    fun unreportedModificationTimeIsAbsentRatherThanTheEpoch() {
        assertNull(megaNode("a.txt", isDirectory = false, sizeBytes = 1, modificationTimeSeconds = 0).modifiedAtEpochMillis)
        assertNull(megaNode("a.txt", isDirectory = false, sizeBytes = 1, modificationTimeSeconds = -1).modifiedAtEpochMillis)
    }
}
