package wattsync.core.browse

import kotlinx.coroutines.test.runTest
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FolderBrowserTest {

    @Test
    fun listsOneLevelOfFoldersAtATime() = runTest {
        val backend = FakeBackend()
        backend.directories.addAll(listOf("photos", "docs", "docs/sub", "photos/2024"))
        backend.files["photos/a.jpg"] = "x".encodeToByteArray()

        val root = FolderBrowser.folders(backend, "")

        assertEquals(listOf("docs", "photos"), root.map { it.path })
        assertEquals(listOf("photos/2024"), FolderBrowser.folders(backend, "photos").map { it.path })
        assertEquals(listOf("docs/sub"), FolderBrowser.folders(backend, "docs").map { it.path })
    }

    @Test
    fun aMissingFolderBrowsesAsEmpty() = runTest {
        val backend = FakeBackend()
        backend.files["a.txt"] = "x".encodeToByteArray()

        assertTrue(FolderBrowser.folders(backend, "missing").isEmpty())
    }

    @Test
    fun filesAreNotOfferedAsFolders() = runTest {
        val backend = FakeBackend()
        backend.files["a.txt"] = "x".encodeToByteArray()
        backend.directories.add("b")

        val folders = FolderBrowser.folders(backend, "")

        assertEquals(listOf("b"), folders.map { it.path })
    }
}
