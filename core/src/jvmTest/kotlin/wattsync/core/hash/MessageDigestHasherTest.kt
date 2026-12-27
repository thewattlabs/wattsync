package wattsync.core.hash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class MessageDigestHasherTest {

    private val hasher = MessageDigestHasher()

    @Test
    fun knownVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hasher.sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hasher.sha256Hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            hasher.sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
    }

    @Test
    fun isDeterministicAndContentSensitive() {
        val a = hasher.sha256Hex("hello".encodeToByteArray())
        assertEquals(a, hasher.sha256Hex("hello".encodeToByteArray()))
        assertNotEquals(a, hasher.sha256Hex("world".encodeToByteArray()))
    }

    @Test
    fun aStreamedDigestEqualsTheOneShotDigestForEveryKind() {
        val hasher = MessageDigestHasher()
        val data = ByteArray(300_000) { index -> (index % 253).toByte() }

        for (kind in DigestKind.entries) {
            for (bufferBytes in listOf(1, 1024, 64 * 1024)) {
                val sink = hasher.incremental(kind)
                var offset = 0
                while (offset < data.size) {
                    val take = minOf(bufferBytes, data.size - offset)
                    sink.update(data, offset, take)
                    offset += take
                }
                val streamed = sink.finishHex()
                val oneShot = when (kind) {
                    DigestKind.SHA256 -> hasher.sha256Hex(data)
                    DigestKind.SHA512 -> hasher.sha512Hex(data)
                    DigestKind.BLAKE3 -> hasher.blake3Hex(data)
                }
                assertEquals(oneShot, streamed, "$kind at $bufferBytes-byte buffers")
            }
        }
    }

    @Test
    fun anEmptyStreamedInputMatchesTheOneShotDigestOfNothing() {
        val hasher = MessageDigestHasher()

        for (kind in DigestKind.entries) {
            val sink = hasher.incremental(kind)
            sink.update(ByteArray(0), 0, 0)
            val oneShot = when (kind) {
                DigestKind.SHA256 -> hasher.sha256Hex(ByteArray(0))
                DigestKind.SHA512 -> hasher.sha512Hex(ByteArray(0))
                DigestKind.BLAKE3 -> hasher.blake3Hex(ByteArray(0))
            }
            assertEquals(oneShot, sink.finishHex(), kind.name)
        }
    }

    @Test
    fun aFinishedBlake3SinkLeavesNoHandleOpen() {
        val before = wattsync.crypto.Blake3Native.blake3OpenHandles()
        val sink = MessageDigestHasher().incremental(DigestKind.BLAKE3)
        sink.update("hello".encodeToByteArray())

        assertEquals("hello".encodeToByteArray().let { MessageDigestHasher().blake3Hex(it) }, sink.finishHex())
        assertEquals(before, wattsync.crypto.Blake3Native.blake3OpenHandles(), "a finished sink has to close its handle")
    }
}
