package wattsync.crypto

/**
 * BLAKE3 over a file that is still arriving.
 *
 * The one-shot [FilenCryptoNative.blake3Hex] needs the whole input, which is exactly what a streamed copy does not have;
 * this is the same digest computed a buffer at a time. The hasher lives in `crypto-core` and is named by a handle: it is
 * never handed to a caller, and a handle that was closed is refused rather than quietly starting a new digest.
 *
 * The same native library `FilenCryptoNative` loads, so a build that cannot find it fails on the first streamed BLAKE3
 * and not at class load: nothing else in this app should stop working because a provider asked for a digest.
 */
object Blake3Native {

    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun blake3New(): Long

    @JvmStatic external fun blake3Update(handle: Long, data: ByteArray): Boolean

    /** The digest so far as lower-case hex ASCII, or `null` for a handle that is not open. */
    @JvmStatic external fun blake3FinishHex(handle: Long): ByteArray?

    @JvmStatic external fun blake3Close(handle: Long): Boolean

    @JvmStatic external fun blake3OpenHandles(): Int
}
