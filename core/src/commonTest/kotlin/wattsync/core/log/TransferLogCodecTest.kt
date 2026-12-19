package wattsync.core.log

import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals

class TransferLogCodecTest {

    @Test
    fun encodeDecodeRoundtrip() {
        val entry = TransferLogEntry(
            id = 42,
            syncPairId = "pair-1",
            timestamp = Clock.System.now(),
            direction = TransferDirection.UPLOAD,
            relativePath = "docs/report.pdf",
            sizeBytes = 12345,
            plaintextSha256 = "abc123",
            ciphertextSha256 = null,
            result = TransferResult.SUCCESS,
            errorMessage = null,
            durationMillis = 100,
        )
        val decoded = TransferLogCodec.decode(TransferLogCodec.encode(entry))
        assertEquals(entry, decoded)
    }

    @Test
    fun decodeHandlesFailureEntries() {
        val entry = TransferLogEntry(
            syncPairId = "pair-2",
            timestamp = Clock.System.now(),
            direction = TransferDirection.DELETE,
            relativePath = "old.txt",
            sizeBytes = 0,
            plaintextSha256 = null,
            ciphertextSha256 = null,
            result = TransferResult.FAILED,
            errorMessage = "HTTP 500: boom",
            durationMillis = 5,
        )
        assertEquals(entry, TransferLogCodec.decode(TransferLogCodec.encode(entry)))
    }
}
