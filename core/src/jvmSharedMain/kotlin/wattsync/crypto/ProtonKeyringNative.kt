package wattsync.crypto

/**
 * The native keyring surface.
 *
 * A keyring is an id and a key is a handle: no call here answers private key material, and the keys stay in the native
 * library, where a caller can only name them. The one vector-returning call is [publicKeyArmor], which answers a public
 * key.
 */
object ProtonKeyringNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun newKeyring(): Long

    @JvmStatic external fun closeKeyring(keyring: Long): Boolean

    @JvmStatic external fun unlock(
        keyring: Long,
        lockedKey: ByteArray,
        passphrase: ByteArray,
    ): Long

    @JvmStatic external fun unlockChild(
        keyring: Long,
        parent: Long,
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        signer: Long,
    ): Long

    @JvmStatic external fun decryptName(
        keyring: Long,
        parent: Long,
        encryptedName: ByteArray,
        signer: Long,
    ): ByteArray?

    @JvmStatic external fun unwrapContentKey(
        keyring: Long,
        node: Long,
        contentKeyPacket: ByteArray,
    ): ByteArray?

    @JvmStatic external fun decryptXattr(
        keyring: Long,
        node: Long,
        encryptedXattr: ByteArray,
        signer: Long,
    ): ByteArray?

    /**
     * The hash Proton indexes a name by, computed with the folder's own hash key inside the library.
     *
     * The folder's `NodeHashKey` is a symmetric secret no caller has any use for on its own, so what crosses here is the
     * encrypted key and the name, and what comes back is the hex digest the service stores.
     */
    @JvmStatic external fun lookupHash(
        keyring: Long,
        folder: Long,
        encryptedHashKey: ByteArray,
        name: ByteArray,
    ): ByteArray?

    @JvmStatic external fun publicKeyArmor(keyring: Long, handle: Long): ByteArray?

    @JvmStatic external fun fingerprint(keyring: Long, handle: Long): ByteArray?

    @JvmStatic external fun closeHandle(keyring: Long, handle: Long): Boolean

    @JvmStatic external fun handleCount(keyring: Long): Int
}
