package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bookkeeping an SDK-backed gateway needs: path to uid, and a folder's recorded children. */
class ProtonNodeIndexTest {

    private fun node(path: String, uid: String, directory: Boolean = path.isEmpty() || !path.contains('.')) =
        ProtonDriveNode(
            path = path,
            isDirectory = directory,
            sizeBytes = if (directory) 0 else 12,
            modifiedAtEpochMillis = 1_700_000_000_000,
            uid = uid,
        )

    @Test
    fun childrenAreTheDirectOnesAndAreListedInPathOrder() {
        val index = ProtonNodeIndex()
        index.put(node("", "root"))
        index.put(node("photos", "uid-photos"))
        index.put(node("photos/2024", "uid-2024"))
        index.put(node("notes.txt", "uid-notes"))

        assertEquals(listOf("notes.txt", "photos"), index.children("").map { it.path })
        assertEquals(listOf("photos/2024"), index.children("photos").map { it.path })
        assertTrue(index.children("photos/missing").isEmpty())
    }

    @Test
    fun pathsAreNormalizedWhenTheyAreRecordedAndWhenTheyAreLookedUp() {
        val index = ProtonNodeIndex()
        index.put(node("a//b/./c.txt", "uid-c"))

        assertEquals("a/b/c.txt", index.node("a/b/c.txt")?.path)
        assertEquals("uid-c", index.node("a/./b/c.txt")?.uid)
        assertNull(index.node("a/b/other.txt"))
    }

    @Test
    fun aNodeIsFoundByItsUidAsWellAsItsPath() {
        val index = ProtonNodeIndex()
        index.put(node("docs/report.pdf", "uid-report"))

        assertEquals("docs/report.pdf", index.nodeByUid("uid-report")?.path)
        assertNull(index.nodeByUid("uid-missing"))
    }

    @Test
    fun removingANodeForgetsBothOfItsIdentities() {
        val index = ProtonNodeIndex()
        index.put(node("docs/report.pdf", "uid-report"))

        assertEquals("uid-report", index.remove("docs/report.pdf")?.uid)
        assertNull(index.node("docs/report.pdf"))
        assertNull(index.nodeByUid("uid-report"))
        assertEquals(0, index.size)
        assertNull(index.remove("docs/report.pdf"))
    }

    @Test
    fun aNodeThatMovedDropsThePathItLeftBehind() {
        val index = ProtonNodeIndex()
        index.put(node("inbox/report.pdf", "uid-report"))
        index.put(node("archive/report.pdf", "uid-report"))

        assertNull(index.node("inbox/report.pdf"))
        assertEquals("archive/report.pdf", index.nodeByUid("uid-report")?.path)
        assertEquals(listOf("archive/report.pdf"), index.children("archive").map { it.path })
    }

    @Test
    fun aDifferentNodeTakingOverAPathDropsTheOldNodesUid() {
        val index = ProtonNodeIndex()
        index.put(node("shared/report.pdf", "uid-old"))
        index.put(node("shared/report.pdf", "uid-new"))

        assertNull(index.nodeByUid("uid-old"))
        assertEquals("uid-new", index.node("shared/report.pdf")?.uid)
    }

    @Test
    fun removingASubtreeDropsEverythingBelowItAndNothingBesideIt() {
        val index = ProtonNodeIndex()
        index.put(node("", "root"))
        index.put(node("photos", "uid-photos"))
        index.put(node("photos/2024", "uid-2024"))
        index.put(node("photos/2024/trip.jpg", "uid-trip", directory = false))
        index.put(node("photos-other", "uid-other"))

        val dropped = index.removeSubtree("photos")

        assertEquals(
            listOf("photos", "photos/2024", "photos/2024/trip.jpg"),
            dropped.map { it.path }.sorted(),
        )
        assertNull(index.node("photos"))
        assertNull(index.node("photos/2024/trip.jpg"))
        assertNull(index.nodeByUid("uid-trip"))
        assertEquals("uid-other", index.node("photos-other")?.uid)
        assertEquals("root", index.node("")?.uid)
    }

    @Test
    fun clearingEmptiesTheIndex() {
        val index = ProtonNodeIndex()
        index.put(node("", "root"))
        index.put(node("photos", "uid-photos"))

        index.clear()

        assertEquals(0, index.size)
        assertNull(index.node(""))
        assertTrue(index.children("").isEmpty())
    }
}
