package wattsync.core.hash

import java.security.MessageDigest
import wattsync.core.filen.JniFilenCrypto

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

    private fun digest(algorithm: String, data: ByteArray): String =
        MessageDigest.getInstance(algorithm)
            .digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
