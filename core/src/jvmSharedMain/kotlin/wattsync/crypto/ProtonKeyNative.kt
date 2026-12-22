package wattsync.crypto

/**
 * OpenPGP secret keys on the Rust core.
 *
 * An unlock never hands key material back: the answer is the primary key's fingerprint in hex, which
 * is what a caller needs to know which key it now holds. The derived passphrase and the unlocked key
 * stay inside the native library, and a failure arrives as an [IllegalStateException] with the reason
 * — a wrong passphrase says so instead of surfacing as a malformed key.
 *
 * The account key and the address keys below it are not here: they are unlocked *into* a keyring, which
 * names them by handle (`ProtonKeyringNative`). Everything left on this surface takes key material per
 * call and answers a fingerprint, for the one unlock that needs no registry.
 */
object ProtonKeyNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    /**
     * One content block, decrypted with the revision's content key.
     *
     * The algorithm travels beside the key because the same bytes under another cipher are not a key: the content-key
     * packet names it and `ProtonContentKey.algorithm` carries it here. Both packet generations Proton's clients write
     * are read, and a block that was tampered with is refused rather than decrypted into something plausible.
     */
    @JvmStatic external fun decryptBlock(
        algorithm: ByteArray,
        key: ByteArray,
        encrypted: ByteArray,
    ): ByteArray?

    /** One content block, encrypted with the revision's content key, as an upload writes it. */
    @JvmStatic external fun encryptBlock(
        algorithm: ByteArray,
        key: ByteArray,
        plaintext: ByteArray,
    ): ByteArray?

    /**
     * A share, link or node key, unlocked through the passphrase its parent holds.
     *
     * Answers the child's fingerprint. The passphrase signature is verified before the passphrase is used, so a
     * passphrase the address key did not sign never unlocks anything.
     */
    @JvmStatic external fun unlockChildKey(
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        parentLockedKey: ByteArray,
        parentPassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): ByteArray?

    /** A node name, decrypted with its parent key and verified against the address key. */
    @JvmStatic external fun decryptName(
        encryptedName: ByteArray,
        parentLockedKey: ByteArray,
        parentPassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): ByteArray?

    /** The HMAC-SHA256 a name is indexed by, in the hex Proton stores it as. */
    @JvmStatic external fun lookupHash(name: ByteArray, hashKey: ByteArray): ByteArray?

    /**
     * The content key a file's blocks are encrypted with, as `{"algorithm","data"}` JSON.
     *
     * The bytes are base64 and the algorithm travels beside them because a caller holding only bytes cannot tell
     * which cipher they are for.
     */
    @JvmStatic external fun unwrapContentKey(
        contentKeyPacket: ByteArray,
        nodeLockedKey: ByteArray,
        nodePassphrase: ByteArray,
    ): ByteArray?

    /** A revision's extended attributes, as the JSON envelope the decrypted message carries. */
    @JvmStatic external fun decryptXattr(
        encryptedXattr: ByteArray,
        nodeLockedKey: ByteArray,
        nodePassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): ByteArray?

    /**
     * The armored public key of a private key block, which is what a signature check takes.
     *
     * Separate from the unlocks because the checks must not be handed key material: a caller holds the address key
     * locked and needs only its public half to verify a name or a set of attributes.
     */
    @JvmStatic external fun publicKeyArmor(lockedKey: ByteArray, passphrase: ByteArray): ByteArray?
}
