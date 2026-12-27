package wattsync.crypto

/**
 * The streaming SHA-1 a revision's extended attributes declare, fed one block at a time.
 *
 * A handle names a hash the native library holds: nothing here can read or replace its state, and a handle that was
 * closed is refused rather than silently restarting. It exists because an upload that streams its blocks never holds the
 * file that [wattsync.core.proton.ProtonKeyring.contentDigest] wants.
 */
object Sha1Native {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun sha1New(): Long

    @JvmStatic external fun sha1Update(handle: Long, buffer: ByteArray, offset: Int, length: Int): Boolean

    /** The digest so far, as the lower-case hex the XAttr declares. */
    @JvmStatic external fun sha1FinishHex(handle: Long): ByteArray

    @JvmStatic external fun sha1Close(handle: Long): Boolean
}
