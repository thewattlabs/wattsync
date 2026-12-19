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
}
