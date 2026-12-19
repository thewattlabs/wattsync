package wattsync.core.spi

import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamCopyTest {

    private val hasher = MessageDigestHasher()

    @Test
    fun streamCopyTransfersContent() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        val content = "hello world streaming".encodeToByteArray()
        source.files["file.txt"] = content

        val result = streamCopy(source, "file.txt", target, "file.txt", hasher)

        assertTrue(target.files["file.txt"]!!.contentEquals(content))
        assertEquals(content.size.toLong(), result.bytesCopied)
        assertEquals(hasher.sha256Hex(content), result.sha256Hex)
    }

    @Test
    fun streamCopyHandlesEmptyFile() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        source.files["empty.txt"] = ByteArray(0)

        val result = streamCopy(source, "empty.txt", target, "empty.txt", hasher)

        assertEquals(0, result.bytesCopied)
        assertTrue(target.files.containsKey("empty.txt"))
        assertEquals(0, target.files["empty.txt"]!!.size)
    }

    @Test
    fun streamCopyHandlesLargeFile() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        val content = ByteArray(200_000) { (it % 256).toByte() }
        source.files["large.bin"] = content

        val result = streamCopy(source, "large.bin", target, "large.bin", hasher, chunkSize = 4096)

        assertTrue(target.files["large.bin"]!!.contentEquals(content))
        assertEquals(content.size.toLong(), result.bytesCopied)
        assertEquals(hasher.sha256Hex(content), result.sha256Hex)
    }

    @Test
    fun hashFileComputesCorrectHash() = runTest {
        val backend = FakeBackend()
        val content = "hash me".encodeToByteArray()
        backend.files["file.txt"] = content

        val result = hashFile(backend, "file.txt", hasher)

        assertEquals(hasher.sha256Hex(content), result.sha256Hex)
        assertEquals(content.size.toLong(), result.bytesCopied)
    }

    @Test
    fun copyStagedWritesToTempThenMoves() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        val content = "staged content".encodeToByteArray()
        source.files["file.txt"] = content

        val result = copyStaged(source, "file.txt", target, "file.txt", hasher)

        assertTrue(target.files["file.txt"]!!.contentEquals(content))
        assertEquals(hasher.sha256Hex(content), result.sha256Hex)
        assertTrue(target.files.keys.none { it.contains("wattsync-staged") })
    }

    @Test
    fun copyStagedReplacesExistingFile() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        source.files["file.txt"] = "new content".encodeToByteArray()
        target.files["file.txt"] = "old content".encodeToByteArray()

        copyStaged(source, "file.txt", target, "file.txt", hasher)

        assertTrue(target.files["file.txt"]!!.contentEquals("new content".encodeToByteArray()))
        assertTrue(target.files.keys.none { it.contains("wattsync-parked") })
    }

    @Test
    fun incrementalHasherMatchesOneShot() {
        val data = "incremental hash test data".encodeToByteArray()
        val oneShot = hasher.sha256Hex(data)

        val incremental = hasher.newIncrementalSha256()
        incremental.update(data, 0, 5)
        incremental.update(data, 5, data.size - 5)
        val hex = incremental.hex()

        assertEquals(oneShot, hex)
    }
}
