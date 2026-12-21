package wattsync.crypto

/**
 * OpenPGP secret keys on the Rust core.
 *
 * An unlock never hands key material back: the answer is the primary key's fingerprint in hex, which
 * is what a caller needs to know which key it now holds. The derived passphrase and the unlocked key
 * stay inside the native library, and a failure arrives as an [IllegalStateException] with the reason
 * — a wrong passphrase says so instead of surfacing as a malformed key.
 */
object ProtonKeyNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun unlockAccountKey(
        armored: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ByteArray?

    /**
     * The address key behind a `Token`/`Signature` pair, unlocked on the native side.
     *
     * The signature is verified there before the address key is unlocked, so a token the account key
     * did not sign never becomes a passphrase.
     */
    @JvmStatic external fun unlockAddressKey(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ByteArray?

    /**
     * The same unlock, answering with the armored private key.
     *
     * Proton's Drive SDK asks the host for a decrypted address private key, so this is the one call
     * that returns key material; whoever holds the answer must zero it when done.
     */
    @JvmStatic external fun unlockAddressKeyArmored(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ByteArray?
}
