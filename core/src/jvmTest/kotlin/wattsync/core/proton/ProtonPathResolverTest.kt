package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException

/**
 * The path language over the SDK's uid-addressed tree: one enumeration per folder, and the distinctions a
 * sync engine depends on — absent is not empty, and a failed listing is not an empty one.
 */
class ProtonPathResolverTest {

    private class FakeSource(
        private val tree: Map<String, List<ProtonNodeEntry>>,
        private val failing: Set<String> = emptySet(),
    ) : ProtonNodeSource {
        val calls = mutableListOf<String>()

        override suspend fun children(folderUid: String): List<ProtonNodeEntry> {
            calls += folderUid
            if (folderUid in failing) throw BackendException("listing $folderUid was refused")
            return tree[folderUid] ?: emptyList()
        }
    }

    private fun entry(name: String, uid: String, directory: Boolean = false) =
        ProtonNodeEntry(
            name = name,
            uid = uid,
            isDirectory = directory,
            sizeBytes = if (directory) 0 else 7,
            modifiedAtEpochMillis = 1_700_000_000_000,
        )

    private fun tree() = mapOf(
        "root" to listOf(
            entry("photos", "uid-photos", directory = true),
            entry("notes.txt", "uid-notes"),
            entry("empty", "uid-empty", directory = true),
        ),
        "uid-empty" to emptyList(),
        "uid-photos" to listOf(entry("2024", "uid-2024", directory = true)),
        "uid-2024" to listOf(entry("trip.jpg", "uid-trip")),
        "uid-notes" to emptyList(),
    )

    private fun resolver(source: ProtonNodeSource = FakeSource(tree())) =
        ProtonPathResolver(ProtonNodeIndex(), source).also { it.root("root") }

    @Test
    fun theRootIsTheAccountRootAndResolvesToItself() {
        val resolver = resolver()

        assertEquals("", runBlocking { resolver.resolve("") }!!.path)
        assertEquals("root", runBlocking { resolver.resolve("") }!!.uid)
    }

    @Test
    fun aNestedPathIsWalkedOneFolderAtATime() {
        val source = FakeSource(tree())
        val resolver = resolver(source)

        val node = runBlocking { resolver.resolve("photos/2024/trip.jpg") }

        assertEquals("uid-trip", node!!.uid)
        assertEquals("photos/2024/trip.jpg", node.path)
        assertEquals(7, node.sizeBytes)
        assertEquals(listOf("root", "uid-photos", "uid-2024"), source.calls)
    }

    @Test
    fun aResolvedPathIsNotAskedForTwice() {
        val source = FakeSource(tree())
        val resolver = resolver(source)

        runBlocking {
            resolver.resolve("photos/2024/trip.jpg")
            resolver.resolve("photos/2024/trip.jpg")
            resolver.children("photos")
        }

        assertEquals(listOf("root", "uid-photos", "uid-2024"), source.calls)
    }

    @Test
    fun anAbsentPathIsNullRatherThanAnEmptyListing() {
        val resolver = resolver()

        assertNull(runBlocking { resolver.resolve("photos/missing.jpg") })
        assertNull(runBlocking { resolver.resolve("photos/2024/trip.jpg/under-a-file") })
    }

    @Test
    fun childrenAreTheDirectOnesInPathOrder() {
        val resolver = resolver()

        val children = runBlocking { resolver.children("") }

        assertEquals(listOf("empty", "notes.txt", "photos"), children.map { it.path })
        assertEquals(listOf("photos/2024"), runBlocking { resolver.children("photos") }.map { it.path })
    }

    @Test
    fun anEmptyFolderIsAskedAboutOnceAndAnswersEmptyEveryTime() {
        val source = FakeSource(tree())
        val resolver = resolver(source)

        assertEquals(0, runBlocking { resolver.children("empty").size })
        assertEquals(0, runBlocking { resolver.children("empty").size })
        assertEquals(listOf("root", "uid-empty"), source.calls)
    }

    @Test
    fun aFileIsNotADirectory() {
        val resolver = resolver()

        val failure = assertFailsWith<BackendException> { runBlocking { resolver.children("notes.txt") } }

        assertEquals("not a directory: notes.txt", failure.message)
    }

    @Test
    fun anAbsentFolderIsNotFoundRatherThanEmpty() {
        val resolver = resolver()

        assertFailsWith<NotFoundException> { runBlocking { resolver.children("photos/missing") } }
    }

    @Test
    fun aRefusedListingPropagatesAndIsNotRememberedAsAnEmptyFolder() {
        val failing = object : ProtonNodeSource {
            var attempts = 0
            override suspend fun children(folderUid: String): List<ProtonNodeEntry> {
                if (folderUid != "root") return emptyList()
                attempts++
                if (attempts == 1) throw BackendException("listing root was refused")
                return listOf(entry("photos", "uid-photos", directory = true))
            }
        }
        val resolver = ProtonPathResolver(ProtonNodeIndex(), failing).also { it.root("root") }

        assertFailsWith<BackendException> { runBlocking { resolver.children("") } }
        assertEquals(listOf("photos"), runBlocking { resolver.children("") }.map { it.path })
    }

    @Test
    fun aNodeTheGatewayCreatedResolvesWithoutAskingTheFolderAgain() {
        val source = FakeSource(tree())
        val resolver = resolver(source)
        runBlocking { resolver.children("") }

        resolver.recordCreated(node("notes.txt", "uid-fresh", directory = false, size = 3))

        val found = runBlocking { resolver.resolve("notes.txt") }!!
        assertEquals("uid-fresh", found.uid)
        assertEquals(3, found.sizeBytes)
        assertEquals(listOf("root"), source.calls)
    }

    @Test
    fun aFolderTheGatewayRemovedTakesItsRecordedDescendantsWithIt() {
        val resolver = resolver()
        runBlocking { resolver.resolve("photos/2024/trip.jpg") }

        resolver.recordRemoved("photos")

        assertNull(runBlocking { resolver.resolve("photos") })
        assertNull(runBlocking { resolver.resolve("photos/2024") })
        assertNull(runBlocking { resolver.resolve("photos/2024/trip.jpg") })
    }

    @Test
    fun aMovedFolderIsReadAgainWhereItNowIsRatherThanWhereItWas() {
        val source = FakeSource(tree())
        val resolver = resolver(source)
        val photos = runBlocking { resolver.require("photos") }
        assertEquals("uid-2024", runBlocking { resolver.resolve("photos/2024") }!!.uid)

        resolver.recordMoved("photos", photos.copy(path = "album"))

        assertEquals("uid-photos", runBlocking { resolver.resolve("album") }!!.uid)
        assertNull(runBlocking { resolver.resolve("photos/2024") })
        assertEquals(
            "uid-trip",
            runBlocking { resolver.resolve("album/2024/trip.jpg") }!!.uid,
        )
    }

    @Test
    fun aMovedFileLeavesTheFolderItCameFromAndIsFoundWhereItWent() {
        val resolver = resolver()
        runBlocking { resolver.children("photos/2024") }
        val trip = runBlocking { resolver.require("photos/2024/trip.jpg") }

        resolver.recordMoved("photos/2024/trip.jpg", trip.copy(path = "photos/trip.jpg"))

        assertEquals(0, runBlocking { resolver.children("photos/2024") }.size)
        assertEquals(
            listOf("photos/2024", "photos/trip.jpg"),
            runBlocking { resolver.children("photos") }.map { it.path },
        )
        assertEquals("uid-trip", runBlocking { resolver.resolve("photos/trip.jpg") }!!.uid)
        assertNull(runBlocking { resolver.resolve("photos/2024/trip.jpg") })
    }

    private fun node(path: String, uid: String, directory: Boolean, size: Long = 0) =
        ProtonDriveNode(
            path = path,
            isDirectory = directory,
            sizeBytes = size,
            modifiedAtEpochMillis = 1_700_000_000_000,
            uid = uid,
        )
}
