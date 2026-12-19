package wattsync.core.spi

import kotlinx.coroutines.test.runTest
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubfolderBackendTest {

    @Test
    fun listScopesToSubfolder() = runTest {
        val inner = FakeBackend()
        inner.files["sub/a.txt"] = "a".encodeToByteArray()
        inner.files["sub/b.txt"] = "b".encodeToByteArray()
        inner.files["other/c.txt"] = "c".encodeToByteArray()
        inner.directories.add("sub")
        inner.directories.add("other")

        val backend = SubfolderBackend(inner, "sub")
        val entries = backend.list("")

        val paths = entries.map { it.path }.toSet()
        assertTrue(paths.contains("a.txt"))
        assertTrue(paths.contains("b.txt"))
        assertFalse(paths.contains("other/c.txt"))
        assertFalse(paths.any { it.startsWith("sub/") })
    }

    @Test
    fun readResolvesWithinSubfolder() = runTest {
        val inner = FakeBackend()
        inner.files["sub/file.txt"] = "content".encodeToByteArray()

        val backend = SubfolderBackend(inner, "sub")
        val content = backend.read("file.txt")

        assertTrue(content.contentEquals("content".encodeToByteArray()))
    }

    @Test
    fun writeResolvesWithinSubfolder() = runTest {
        val inner = FakeBackend()
        inner.directories.add("sub")

        val backend = SubfolderBackend(inner, "sub")
        backend.write("new.txt", "data".encodeToByteArray())

        assertTrue(inner.files.containsKey("sub/new.txt"))
        assertFalse(inner.files.containsKey("new.txt"))
    }

    @Test
    fun deleteResolvesWithinSubfolder() = runTest {
        val inner = FakeBackend()
        inner.files["sub/file.txt"] = "data".encodeToByteArray()
        inner.files["other/file.txt"] = "other".encodeToByteArray()

        val backend = SubfolderBackend(inner, "sub")
        backend.delete("file.txt", recursive = false)

        assertFalse(inner.files.containsKey("sub/file.txt"))
        assertTrue(inner.files.containsKey("other/file.txt"))
    }

    @Test
    fun moveResolvesBothPaths() = runTest {
        val inner = FakeBackend()
        inner.files["sub/a.txt"] = "data".encodeToByteArray()
        inner.directories.add("sub")

        val backend = SubfolderBackend(inner, "sub")
        backend.move("a.txt", "b.txt")

        assertFalse(inner.files.containsKey("sub/a.txt"))
        assertTrue(inner.files.containsKey("sub/b.txt"))
    }

    @Test
    fun metadataResolvesWithinSubfolder() = runTest {
        val inner = FakeBackend()
        inner.files["sub/file.txt"] = "12345".encodeToByteArray()

        val backend = SubfolderBackend(inner, "sub")
        val meta = backend.metadata("file.txt")

        assertEquals(5, meta.sizeBytes)
        assertFalse(meta.isDirectory)
    }

    @Test
    fun nestedSubfolder() = runTest {
        val inner = FakeBackend()
        inner.files["a/b/c.txt"] = "nested".encodeToByteArray()
        inner.directories.add("a")
        inner.directories.add("a/b")

        val backend = SubfolderBackend(inner, "a/b")
        val content = backend.read("c.txt")

        assertTrue(content.contentEquals("nested".encodeToByteArray()))
    }

    @Test
    fun streamingResolvesWithinSubfolder() = runTest {
        val inner = FakeBackend()
        inner.files["sub/file.txt"] = "streamed".encodeToByteArray()

        val backend = SubfolderBackend(inner, "sub")
        val input = backend.openInputStream("file.txt")
        val buffer = ByteArray(1024)
        val read = input.read(buffer, 0, buffer.size)
        input.close()

        assertEquals(8, read)
        assertTrue(buffer.copyOf(8).contentEquals("streamed".encodeToByteArray()))
    }
}
