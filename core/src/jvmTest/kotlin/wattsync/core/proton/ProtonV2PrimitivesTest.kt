package wattsync.core.proton

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import wattsync.crypto.Sha1Native

/**
 * The two primitives a v2 block place needs, through the JNI surface.
 *
 * The token is arithmetic over the revision's content key packet, so it can be asserted without a key at all; the SHA-1 is
 * the XAttr's digest, so it is asserted against the JDK's own answer over the same bytes.
 */
class ProtonV2PrimitivesTest {

    @Test
    fun theVerificationTokenIsTheCodeXoredWithTheHeadOfTheCiphertext() {
        val keyring = JniProtonKeyring()
        try {
            val packet = ByteArray(40) { index -> index.toByte() }
            val encrypted = ByteArray(40) { index -> (index * 2).toByte() }

            val token = keyring.verificationToken(encode(packet), encrypted)

            val expected = ByteArray(32) { index -> (packet[8 + index].toInt() xor encrypted[index].toInt()).toByte() }
            assertContentEquals(expected, token)
        } finally {
            keyring.close()
        }
    }

    @Test
    fun aPacketShorterThanTheCodeIsRefused() {
        val keyring = JniProtonKeyring()
        try {
            assertFailsWith<ProtonKeyException> {
                keyring.verificationToken(encode(ByteArray(8)), ByteArray(8))
            }
        } finally {
            keyring.close()
        }
    }

    @Test
    fun aStreamedSha1MatchesTheJdkOverTheSameBytes() {
        val bytes = ByteArray(70_000) { index -> (index % 251).toByte() }
        val handle = Sha1Native.sha1New()
        try {
            var offset = 0
            while (offset < bytes.size) {
                val length = minOf(4096, bytes.size - offset)
                Sha1Native.sha1Update(handle, bytes, offset, length)
                offset += length
            }
            val streamed = Sha1Native.sha1FinishHex(handle).decodeToString()

            val whole = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(whole, streamed)
        } finally {
            Sha1Native.sha1Close(handle)
        }
    }

    private fun encode(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(bytes)
}
