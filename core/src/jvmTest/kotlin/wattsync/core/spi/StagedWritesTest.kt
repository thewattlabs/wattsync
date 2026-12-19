package wattsync.core.spi

import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StagedWritesTest {

    @Test
    fun aParkedCopyIsRestoredWhenTheLiveNameIsGone() = runTest {
        val backend = FakeBackend()
        backend.files["dir/file.txt$PARKED_SUFFIX"] = "previous".encodeToByteArray()

        val recovery = backend.recoverStagedWrites(backend.list(""))

        assertEquals(listOf("dir/file.txt"), recovery.restoredPaths)
        assertTrue(backend.files.containsKey("dir/file.txt"))
        assertFalse(backend.files.containsKey("dir/file.txt$PARKED_SUFFIX"))
    }

    @Test
    fun aParkedCopyOfALiveFileIsNotRestored() = runTest {
        val backend = FakeBackend()
        backend.files["file.txt"] = "current".encodeToByteArray()
        backend.files["file.txt$PARKED_SUFFIX"] = "previous".encodeToByteArray()

        val recovery = backend.recoverStagedWrites(backend.list(""))

        assertTrue(recovery.restoredPaths.isEmpty())
        assertEquals("current", backend.files["file.txt"]!!.decodeToString())
        assertEquals("previous", backend.files["file.txt$PARKED_SUFFIX"]!!.decodeToString())
    }

    @Test
    fun incompleteStagingFilesAreNotTreatedAsContent() = runTest {
        val backend = FakeBackend()
        backend.files[stagedPath("file.txt")] = "half written".encodeToByteArray()

        val recovery = backend.recoverStagedWrites(backend.list(""))

        assertTrue(recovery.restoredPaths.isEmpty())
        assertFalse(backend.files.containsKey("file.txt"))
    }

    @Test
    fun duplicateCopiesWithinOneBackend() = runTest {
        val backend = FakeBackend()
        backend.files["a.txt"] = "payload".encodeToByteArray()
        val hasher = MessageDigestHasher()

        val result = backend.duplicate("a.txt", "b.txt", hasher)

        assertEquals("payload", backend.files["b.txt"]!!.decodeToString())
        assertEquals(hasher.sha256Hex("payload".encodeToByteArray()), result.sha256Hex)
        assertEquals(7L, result.bytesCopied)
    }
}
