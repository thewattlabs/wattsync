package wattsync.core.proton

/**
 * The cipher a revision's blocks are read and written with.
 *
 * Proton does not encrypt a file as one message: it cuts it into blocks of at most 4 MiB of plaintext and encrypts each
 * one as an OpenPGP message whose session key is the revision's content key — `gopenpgp`'s
 * `SessionKey.Encrypt`/`Decrypt`, and the newer Drive SDK's `encryptBlock`/`decryptBlock` one packet generation later.
 * So this is two calls, not a stream: a caller hands one block at a time and gets one block back, because the block
 * boundaries are the file's own and only the XAttr knows them.
 *
 * The key is [ProtonContentKey] — the algorithm and the key bytes that `unwrapContentKey` recovers from the node key —
 * rather than a handle, because a content key belongs to one revision and is not part of the key hierarchy.
 */
interface ProtonContentCipher {
    fun encryptBlock(contentKey: ProtonContentKey, plaintext: ByteArray): ByteArray

    fun decryptBlock(contentKey: ProtonContentKey, encrypted: ByteArray): ByteArray
}
