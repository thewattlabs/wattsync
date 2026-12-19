package wattsync.core.local

import wattsync.core.spi.BackendException
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class NioLocalBackendTest {

    private lateinit var root: File
    private lateinit var backend: NioLocalBackend

    @BeforeTest
    fun setup() {
        root = Files.createTempDirectory("wattsync-nio-test").toFile()
        backend = NioLocalBackend(root)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun writeReadMetadataRoundtrip() = runTest {
        backend.write("sub/hello.txt", "world".encodeToByteArray())
        assertContentEquals("world".encodeToByteArray(), backend.read("sub/hello.txt"))
        val meta = backend.metadata("sub/hello.txt")
        assertEquals(5L, meta.sizeBytes)
        assertTrue(File(root, "sub/hello.txt").exists())
    }

    @Test
    fun listIsRecursiveWithRelativePaths() = runTest {
        backend.write("a.txt", byteArrayOf(1))
        backend.write("sub/b.txt", byteArrayOf(2))
        backend.write("sub/deep/c.txt", byteArrayOf(3))
        val entries = backend.list("")
        val paths = entries.map { it.path }.toSet()
        assertEquals(setOf("a.txt", "sub", "sub/b.txt", "sub/deep", "sub/deep/c.txt"), paths)
        assertTrue(entries.first { it.path == "sub" }.isDirectory)
        assertFalse(entries.first { it.path == "a.txt" }.isDirectory)
        assertEquals(1L, entries.first { it.path == "a.txt" }.sizeBytes)
    }

    @Test
    fun moveOverwritesExistingTarget() = runTest {
        backend.write("a.txt", "one".encodeToByteArray())
        backend.write("b.txt", "two".encodeToByteArray())
        backend.move("a.txt", "b.txt")
        assertContentEquals("one".encodeToByteArray(), backend.read("b.txt"))
        assertFailsWith<BackendException> { backend.read("a.txt") }
    }

    @Test
    fun deleteRemovesFiles() = runTest {
        backend.write("a.txt", byteArrayOf(1))
        backend.delete("a.txt", recursive = false)
        assertFalse(File(root, "a.txt").exists())
        backend.delete("a.txt", recursive = false)
    }

    @Test
    fun pathTraversalIsRejected() = runTest {
        assertFailsWith<Exception> { backend.read("../outside.txt") }
        assertFailsWith<Exception> { backend.write("../../evil.txt", byteArrayOf(1)) }
    }

    @Test
    fun createDirectoryCreatesNestedPaths() = runTest {
        backend.createDirectory("x/y/z")
        assertTrue(File(root, "x/y/z").isDirectory)
    }
}
