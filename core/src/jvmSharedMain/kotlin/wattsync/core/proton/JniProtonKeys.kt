package wattsync.core.proton

import wattsync.crypto.ProtonKeyNative

/** [ProtonKeys] on the Rust core, through `ProtonKeyNative`. */
class JniProtonKeys : ProtonKeys {
    override fun unlockAccountKey(
        lockedArmor: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): String = unlock("the account key") {
        ProtonKeyNative.unlockAccountKey(lockedArmor, password, keySalt)
    }

    override fun unlockAddressKey(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): String = unlock("the address key") {
        ProtonKeyNative.unlockAddressKey(
            addressKey,
            encryptedToken,
            tokenSignature,
            accountKey,
            password,
            keySalt,
        )
    }

    override fun unlockAddressKeyArmored(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ByteArray = unlockBytes("the address key") {
        ProtonKeyNative.unlockAddressKeyArmored(
            addressKey,
            encryptedToken,
            tokenSignature,
            accountKey,
            password,
            keySalt,
        )
    }

    private fun unlockBytes(what: String, call: () -> ByteArray?): ByteArray = try {
        call() ?: throw ProtonKeyException("$what unlock returned no key")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "$what could not be unlocked", e)
    }

    private fun unlock(what: String, call: () -> ByteArray?): String = try {
        call()?.decodeToString() ?: throw ProtonKeyException("$what unlock returned no fingerprint")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "$what could not be unlocked", e)
    }
}
