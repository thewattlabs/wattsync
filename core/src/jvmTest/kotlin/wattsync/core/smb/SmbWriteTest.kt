package wattsync.core.smb

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.BackendException

/**
 * What a sink does when the share accepts less than it was offered.
 *
 * An SMB2 WRITE answers how many bytes the server took, and that is not always the length the caller passed. The rule
 * that has to hold is the one this file pins: every byte is finally written, and a server that makes no progress is a
 * failure rather than a silent truncation. It is here rather than in `SmbjGatewayTest` because it is a rule about the
 * loop, not about a share — the loop is what `SmbjGateway.openSink` calls.
 */
class SmbWriteTest {

    @Test
    fun aServerThatTakesAHundredBytesAtATimeStillGetsEveryByte() = runTest {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val landed = ByteArray(1000)
        var requests = 0

        val end = writeFully("staged.bin", payload, 0, payload.size, 0L) { at, offset, length ->
            requests += 1
            val take = minOf(length, 100)
            payload.copyInto(landed, at.toInt(), offset, offset + take)
            take
        }

        assertEquals(1000L, end, "the sink ends at the byte the next write belongs at")
        assertEquals(10, requests, "a hundred bytes at a time is ten requests, not one")
        assertContentEquals(payload, landed, "and what landed is the buffer that was offered")
    }

    @Test
    fun thePositionAndTheOffsetAdvanceByWhatWasAccepted() = runTest {
        val payload = "0123456789".encodeToByteArray()
        val landed = ByteArray(20)
        val offeredAt = mutableListOf<Long>()

        writeFully("staged.bin", payload, 0, payload.size, 4L) { at, offset, length ->
            offeredAt += at
            val take = minOf(length, 3)
            payload.copyInto(landed, at.toInt(), offset, offset + take)
            take
        }

        assertEquals(listOf(4L, 7L, 10L, 13L), offeredAt, "each request starts where the last one stopped")
        assertContentEquals(payload, landed.copyOfRange(4, 14), "the bytes land in the order they were offered")
    }

    @Test
    fun aShareThatAcceptsNothingFailsInsteadOfTruncating() = runTest {
        val payload = ByteArray(64)

        val failure = assertFailsWith<BackendException> {
            writeFully("staged.bin", payload, 0, payload.size, 0L) { _, _, _ -> 0 }
        }

        assertEquals(
            true,
            failure.message.orEmpty().contains("accepted 0 bytes of the 64"),
            "the message says what the share refused: ${failure.message}",
        )
    }

    @Test
    fun anEmptyWriteCostsNoRequest() = runTest {
        var requests = 0

        val end = writeFully("staged.bin", ByteArray(8), 0, 0, 8L) { _, _, _ ->
            requests += 1
            0
        }

        assertEquals(8L, end)
        assertEquals(0, requests, "nothing to write is not a failure")
    }
}
