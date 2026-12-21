package wattsync.core.proton

import wattsync.crypto.ProtonKeyNative

/** [ProtonKeys] on the Rust core, through `ProtonKeyNative`. */
class JniProtonKeys : ProtonKeys {
    override fun unlockAccountKey(
        lockedArmor: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): String = try {
        ProtonKeyNative.unlockAccountKey(lockedArmor, password, keySalt)?.decodeToString()
            ?: throw ProtonKeyException("the account key unlock returned no fingerprint")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(
            e.message ?: "the account key could not be unlocked",
            e,
        )
    }
}
