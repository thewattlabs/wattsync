package wattsync.core.spi

import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun theSourceStreamIsClosedWhenTheTargetCannotBeOpened() = runTest {
        val source = FakeBackend()
        source.files["big.bin"] = ByteArray(4096) { 1 }
        var opened = 0
        var closed = 0
        val tracked = object : wattsync.core.spi.Backend by source {
            override suspend fun openInputStream(path: String): wattsync.core.spi.BackendInputStream {
                opened++
                val inner = source.openInputStream(path)
                return object : wattsync.core.spi.BackendInputStream {
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        inner.read(buffer, offset, length)

                    override suspend fun close() {
                        closed++
                        inner.close()
                    }
                }
            }
        }
        val brokenTarget = object : wattsync.core.spi.Backend by FakeBackend() {
            override suspend fun openOutputStream(
                path: String,
                sizeBytes: Long?,
            ): wattsync.core.spi.BackendOutputStream =
                throw wattsync.core.spi.BackendException("cannot open the target")
        }

        assertFailsWith<wattsync.core.spi.BackendException> {
            streamCopy(tracked, "big.bin", brokenTarget, "out.bin", hasher)
        }

        assertEquals(1, opened)
        assertEquals(1, closed)
    }

    @Test
    fun streamCopyPassesTheExpectedSizeToTheTarget() = runTest {
        val source = FakeBackend()
        val target = FakeBackend()
        source.files["file.bin"] = ByteArray(1000) { 3 }
        var reportedSize: Long? = -1

        val measuring = object : wattsync.core.spi.Backend by target {
            override suspend fun openOutputStream(
                path: String,
                sizeBytes: Long?,
            ): wattsync.core.spi.BackendOutputStream {
                reportedSize = sizeBytes
                return target.openOutputStream(path, sizeBytes)
            }
        }

        streamCopy(source, "file.bin", measuring, "file.bin", hasher, sizeBytes = 1000)

        assertEquals(1000L, reportedSize)
    }
}
