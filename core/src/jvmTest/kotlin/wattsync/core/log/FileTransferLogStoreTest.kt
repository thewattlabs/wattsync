package wattsync.core.log

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileTransferLogStoreTest {

    private lateinit var dir: File
    private lateinit var store: FileTransferLogStore

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-log-test").toFile()
        store = FileTransferLogStore(File(dir, "nested/transfer-log.jsonl"))
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun entry(pairId: String, path: String, direction: TransferDirection = TransferDirection.UPLOAD) =
        TransferLogEntry(
            syncPairId = pairId,
            timestamp = Clock.System.now(),
            direction = direction,
            relativePath = path,
            sizeBytes = 10,
            plaintextSha256 = "hash-$path",
            ciphertextSha256 = null,
            result = TransferResult.SUCCESS,
            errorMessage = null,
            durationMillis = 1,
        )

    @Test
    fun appendAndReadBack() = runTest {
        store.append(entry("pair-1", "a.txt"))
        store.append(entry("pair-1", "b.txt"))
        store.append(entry("pair-2", "c.txt"))
        val all = store.allEntries()
        assertEquals(3, all.size)
        assertEquals(listOf("a.txt", "b.txt"), store.entriesForPair("pair-1").map { it.relativePath })
        assertEquals("hash-a.txt", all.first { it.relativePath == "a.txt" }.plaintextSha256)
    }

    @Test
    fun persistsAcrossStoreInstances() = runTest {
        store.append(entry("pair-1", "a.txt"))
        val reloaded = FileTransferLogStore(File(dir, "nested/transfer-log.jsonl"))
        assertEquals(1, reloaded.allEntries().size)
        assertTrue(reloaded.allEntries().first().relativePath == "a.txt")
    }

    @Test
    fun emptyWhenFileMissing() = runTest {
        assertEquals(0, store.allEntries().size)
    }
}
