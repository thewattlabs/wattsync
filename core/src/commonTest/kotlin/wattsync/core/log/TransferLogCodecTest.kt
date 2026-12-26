package wattsync.core.log

import kotlin.time.Clock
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
    fun aLineThatStillCarriesACiphertextDigestDecodes() {
        val line = """{"id":7,"syncPairId":"pair-3","timestamp":"2025-01-02T03:04:05Z",""" +
            """"direction":"UPLOAD","relativePath":"a.txt","sizeBytes":3,""" +
            """"plaintextSha256":"aa","ciphertextSha256":"bb","result":"SUCCESS",""" +
            """"errorMessage":null,"durationMillis":1}"""

        val decoded = TransferLogCodec.decode(line)

        assertEquals("aa", decoded.plaintextSha256)
        assertEquals("bb", decoded.ciphertextSha256, "an older line keeps what it recorded")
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
