package wattsync.core.mega

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class MegaPathWalkTest {

    private class Node(val path: String, val isDirectory: Boolean)

    private val root = Node("", true)

    private val tree = mapOf(
        "" to listOf(
            Node("photos", true),
            Node("report:2024.pdf", false),
            Node("""a\b.txt""", false),
        ),
        "photos" to listOf(Node("photos/cat.jpg", false)),
    )

    private fun resolve(path: String): Node? = MegaPathWalk.resolve(
        path,
        root = { root },
        children = { node -> tree[node.path].orEmpty() },
        name = { node -> node.path.substringAfterLast('/') },
        isDirectory = { node -> node.isDirectory },
    )

    @Test
    fun emptyPathIsTheRoot() {
        assertSame(root, resolve(""))
    }

    @Test
    fun nestedPathResolvesToTheLeaf() {
        assertEquals("photos/cat.jpg", resolve("photos/cat.jpg")?.path)
        assertEquals("photos", resolve("photos")?.path)
    }

    @Test
    fun colonAndBackslashNamesResolve() {
        assertEquals("report:2024.pdf", resolve("report:2024.pdf")?.path)
        assertEquals("""a\b.txt""", resolve("""a\b.txt""")?.path)
    }

    @Test
    fun missingNameIsAbsent() {
        assertNull(resolve("photos/missing.jpg"))
        assertNull(resolve("missing"))
        assertNull(resolve("missing/deeper"))
    }

    @Test
    fun pathThroughAFileIsAbsent() {
        assertNull(resolve("photos/cat.jpg/deeper"))
    }
}
