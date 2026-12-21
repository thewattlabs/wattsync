package wattsync.core.proton

import wattsync.core.spi.BackendException

/** Why a Proton key could not be unlocked. */
class ProtonKeyException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * Proton's key hierarchy, as far as unlocking it.
 *
 * The account key arrives locked with a passphrase derived from the login password and the per-key
 * salt `/core/v4/keys/salts` returns. An address key arrives locked with a passphrase carried in its
 * own `Token` field — an OpenPGP message encrypted to the account key — together with a detached
 * `Signature` over that passphrase. Both steps are here; the share and volume keys above an address
 * key are not yet.
 *
 * The implementation returns the key's fingerprint rather than the key: everything that uses the
 * unlocked key does so on the native side, so an unencrypted private key has no reason to reach the
 * JVM heap.
 */
interface ProtonKeys {
    fun unlockAccountKey(lockedArmor: ByteArray, password: ByteArray, keySalt: ByteArray): String

    /**
     * Unlock an address key through the passphrase its `Token` carries.
     *
     * The signature is verified before the address key is unlocked: a server that could hand over an
     * unsigned passphrase together with a key of its own choosing would hold the address.
     */
    fun unlockAddressKey(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): String

    /**
     * The same unlock, answering with the armored private key the Drive SDK asks for.
     *
     * This is the one call in this interface that returns key material. Keep the answer in memory,
     * pass it to the SDK, and zero it when the SDK is done — `ProtonDecryptedAddressKeys.close` does
     * that for the address keys.
     */
    fun unlockAddressKeyArmored(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ByteArray
}
