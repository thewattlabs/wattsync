package wattsync.core.log

import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogRobustnessTest {

    private fun entry(path: String, pair: String = "p1") = TransferLogEntry(
        syncPairId = pair,
        timestamp = Clock.System.now(),
        direction = TransferDirection.UPLOAD,
        relativePath = path,
        sizeBytes = path.length.toLong(),
        plaintextSha256 = "hash",
        ciphertextSha256 = null,
        result = TransferResult.SUCCESS,
        errorMessage = null,
        durationMillis = 1,
    )

    private fun tempFile(): File =
        File(Files.createTempDirectory("wattsync-log").toFile(), "transfer-log.jsonl")

    @Test
    fun truncatedLineDoesNotBreakTheLog() = runTest {
        val file = tempFile()
        val store = FileTransferLogStore(file)
        store.append(entry("a.txt"))
        store.append(entry("b.txt"))
        file.appendText("{\"syncPairId\":\"p1\",\"timestamp\":\"2026-01-0")

        val recovered = store.allEntries()
        assertEquals(listOf("a.txt", "b.txt"), recovered.map { it.relativePath })
    }

    @Test
    fun entriesSurviveReopeningTheStore() = runTest {
        val file = tempFile()
        FileTransferLogStore(file).append(entry("a.txt"))
        val entries = FileTransferLogStore(file).entriesForPair("p1")
        assertEquals(1, entries.size)
        assertEquals("a.txt", entries.single().relativePath)
    }

    @Test
    fun logIsCompactedInsteadOfGrowingForever() = runTest {
        val file = tempFile()
        val store = FileTransferLogStore(
            file,
            maxBytesBeforeCompaction = 8 * 1024,
            retainedEntriesOnCompaction = 50,
        )
        repeat(400) { index -> store.append(entry("file-$index.txt")) }

        val entries = store.allEntries()
        assertTrue(entries.isNotEmpty())
        assertTrue(entries.size <= 400)
        assertEquals("file-399.txt", entries.last().relativePath)
        assertTrue(file.length() < 200 * 1024, "compaction must cap the log size, was ${file.length()}")
    }
}
