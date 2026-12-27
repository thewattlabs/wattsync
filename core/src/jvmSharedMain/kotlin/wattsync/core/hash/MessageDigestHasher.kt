package wattsync.core.hash

import java.security.MessageDigest
import wattsync.core.filen.JniFilenCrypto
import wattsync.crypto.Blake3Native

/**
 * [Hasher] over the JDK's own digests, with BLAKE3 taken from `crypto-core`.
 *
 * It lives in `jvmSharedMain` because both targets need the identical implementation: the class used to
 * exist twice, byte for byte, in `jvmMain` and `androidMain`, and a third method that has to reach the
 * native library is the moment two copies become two behaviours.
 *
 * BLAKE3 is created lazily and only when asked for. Loading `wattsync_crypto` on a build that has no
 * native library would fail at construction, and every run constructs a hasher whether or not a provider
 * ever asks for a BLAKE3 — a digest nobody requested must not be the reason an app cannot start.
 */
class MessageDigestHasher : Hasher {

    private val blake3: wattsync.core.filen.FilenCrypto by lazy { JniFilenCrypto() }

    override fun sha256Hex(data: ByteArray): String = digest("SHA-256", data)

    override fun sha512Hex(data: ByteArray): String = digest("SHA-512", data)

    override fun blake3Hex(data: ByteArray): String = blake3.blake3Hex(data)

    override fun incremental(kind: DigestKind): DigestSink = when (kind) {
        DigestKind.SHA256 -> MessageDigestSink("SHA-256")
        DigestKind.SHA512 -> MessageDigestSink("SHA-512")
        DigestKind.BLAKE3 -> Blake3Sink()
    }

    private fun digest(algorithm: String, data: ByteArray): String =
        MessageDigest.getInstance(algorithm)
            .digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** SHA-256 or SHA-512 as it arrives: the JDK has kept a streaming digest since always. */
private class MessageDigestSink(algorithm: String) : DigestSink {

    private val digest = MessageDigest.getInstance(algorithm)
    private var answer: String? = null

    override fun update(buffer: ByteArray, offset: Int, length: Int) {
        check(answer == null) { "a digest sink cannot be updated after it was finished" }
        digest.update(buffer, offset, length)
    }

    override fun finishHex(): String = answer ?: digest.digest().toHex().also { answer = it }
}

/**
 * BLAKE3 as it arrives, through the handle in `crypto-core`.
 *
 * A range update copies the range, because the native call takes the bytes it is given and the JNI layer copies the
 * array: worth it only where it is used, and it is used for providers that publish a BLAKE3 rather than for the digest
 * every transfer records.
 */
private class Blake3Sink : DigestSink {

    private val handle = Blake3Native.blake3New()
    private var answer: String? = null

    override fun update(buffer: ByteArray, offset: Int, length: Int) {
        check(answer == null) { "a digest sink cannot be updated after it was finished" }
        require(length >= 0 && offset >= 0 && offset + length <= buffer.size) { "range outside the buffer" }
        if (length == 0) return
        val slice = if (offset == 0 && length == buffer.size) buffer else buffer.copyOfRange(offset, offset + length)
        check(Blake3Native.blake3Update(handle, slice)) { "the BLAKE3 handle was closed before the digest finished" }
    }

    override fun finishHex(): String {
        answer?.let { return it }
        val hex = Blake3Native.blake3FinishHex(handle)?.decodeToString()
            ?: throw IllegalStateException("the BLAKE3 handle was closed before the digest finished")
        Blake3Native.blake3Close(handle)
        return hex.also { answer = it }
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
