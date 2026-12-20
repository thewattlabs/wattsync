package wattsync.core.spi

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import wattsync.core.test.FakeBackend

class ListingTest {

    private fun tree() = FakeBackend().apply {
        directories.addAll(listOf("photos", "photos/2024", "docs"))
        files["photos/a.jpg"] = ByteArray(1)
        files["photos/2024/b.jpg"] = ByteArray(2)
        files["photos/2024/c.jpg"] = ByteArray(2)
        files["docs/note.txt"] = ByteArray(3)
        files["root.txt"] = ByteArray(4)
    }

    @Test
    fun rootChildrenAreOneLevelDeepAndDirectoriesFirst() = runTest {
        val children = tree().listChildren("")

        assertEquals(listOf("docs", "photos", "root.txt"), children.map { it.path })
    }

    @Test
    fun aFolderShowsItsOwnChildrenOnly() = runTest {
        val children = tree().listChildren("photos")

        assertEquals(listOf("photos/2024", "photos/a.jpg"), children.map { it.path })
    }

    @Test
    fun aNestedFolderShowsItsFilesWithoutRepeatingTheParents() = runTest {
        val children = tree().listChildren("photos/2024")

        assertEquals(listOf("photos/2024/b.jpg", "photos/2024/c.jpg"), children.map { it.path })
    }

    @Test
    fun aTrailingSlashIsTheSameFolder() = runTest {
        assertEquals(
            tree().listChildren("photos").map { it.path },
            tree().listChildren("photos/").map { it.path },
        )
    }

    @Test
    fun anEmptyFolderListsNothing() = runTest {
        val backend = tree()
        backend.directories.add("empty")

        assertEquals(emptyList(), backend.listChildren("empty"))
    }

    @Test
    fun aMissingFolderThrowsInsteadOfLookingEmpty() = runTest {
        assertFailsWith<NotFoundException> { tree().listChildren("does-not-exist") }
    }

    @Test
    fun searchMatchesPathsCaseInsensitively() = runTest {
        val results = tree().search("2024")

        assertEquals(listOf("photos/2024", "photos/2024/b.jpg", "photos/2024/c.jpg"), results.map { it.path })
    }

    @Test
    fun searchListsTheTreeOnce() = runTest {
        val backend = tree()

        backend.search("jpg")

        assertEquals(1, backend.listCalls, "search must not list a subtree per directory")
    }

    @Test
    fun searchPutsDirectoriesFirstAndStopsAtTheLimit() = runTest {
        val backend = tree()

        val limited = backend.search("photo", maxResults = 2)

        assertEquals(listOf("photos", "photos/2024"), limited.map { it.path })
    }

    @Test
    fun aBlankQueryReturnsNothingWithoutListing() = runTest {
        val backend = tree()

        assertEquals(emptyList(), backend.search("   "))
        assertEquals(0, backend.listCalls)
    }

    @Test
    fun aFailedListingFailsTheBrowse() = runTest {
        val backend = tree()
        backend.failListFor = ""

        assertFailsWith<BackendException> { backend.listChildren("") }
    }

    @Test
    fun aFailedListingFailsTheSearch() = runTest {
        val backend = tree()
        backend.failListFor = ""

        assertFailsWith<BackendException> { backend.search("jpg") }
    }
}
