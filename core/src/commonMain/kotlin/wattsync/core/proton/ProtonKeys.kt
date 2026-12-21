package wattsync.core.proton

import wattsync.core.spi.BackendException

/** Why a Proton key could not be unlocked. */
class ProtonKeyException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * Proton's key hierarchy, as far as unlocking it.
 *
 * The account key arrives locked with a passphrase derived from the login password and the per-key
 * salt `/core/v4/keys/salts` returns; an address key is locked with a passphrase carried in its own
 * `Token` field, itself encrypted to the account key. Only the first step exists: the second needs
 * OpenPGP message decryption, which is the next slice of #44.
 *
 * The implementation returns the key's fingerprint rather than the key: everything that uses the
 * unlocked key does so on the native side, so an unencrypted private key has no reason to reach the
 * JVM heap.
 */
interface ProtonKeys {
    fun unlockAccountKey(lockedArmor: ByteArray, password: ByteArray, keySalt: ByteArray): String
}
