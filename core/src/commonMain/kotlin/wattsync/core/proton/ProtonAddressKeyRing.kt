package wattsync.core.proton

/**
 * One key of an address, as `/core/v4/addresses` returns it.
 *
 * The private key is locked; [token] is the OpenPGP message carrying its passphrase, encrypted to the
 * account key, and [signature] is the account key's detached signature over that passphrase.
 */
class ProtonAddressKey(
    val keyId: String,
    val active: Boolean,
    val privateKey: ByteArray,
    val token: ByteArray,
    val signature: ByteArray,
    val primary: Boolean = false,
    val flags: Int = 0,
) {
    /**
     * Proton's key-state bitmap, as `/core/v4/addresses` returns it: bit 0 means the key is not
     * compromised, so signatures from it can be trusted; bit 1 means it is still in use, so material can
     * be encrypted to it. Both names come from `go-proton-api`'s `KeyStateTrusted` / `KeyStateActive`,
     * which is where the mapping was read.
     */
    val allowedForVerification: Boolean get() = flags and TRUSTED_FLAG != 0

    val allowedForEncryption: Boolean get() = flags and ACTIVE_FLAG != 0

    private companion object {
        const val TRUSTED_FLAG = 1
        const val ACTIVE_FLAG = 2
    }
}

/**
 * The decrypted keys of one address, in memory only.
 *
 * Proton's Drive SDK asks the host for a decrypted address private key as a `ByteArray`, so the
 * unlocked armor has to exist on the JVM side while the SDK uses it. [close] zeroes every buffer this
 * object handed out, and holding it longer than the SDK call it was made for is a mistake the type
 * cannot prevent — which is why nothing here caches.
 */
class ProtonDecryptedAddressKeys(
    private val byKeyId: Map<String, ByteArray>,
) : AutoCloseable {
    val keyIds: Set<String> get() = byKeyId.keys

    fun privateKey(keyId: String): ByteArray =
        byKeyId[keyId] ?: throw ProtonKeyException("the address has no unlocked key $keyId")

    override fun close() {
        byKeyId.values.forEach { it.fill(0) }
    }
}

/**
 * Unlocks the keys of an address through the account key, which is what the SDK's
 * `UserAddressResolver` needs before it can read a share.
 *
 * Inactive keys are skipped: the server keeps them for old signatures, and a signature check that
 * accepted one would be checking against a key the address no longer uses. An address with no active
 * key is an error rather than an empty answer, because "no key" and "not unlocked" must not look the
 * same to the caller.
 */
class ProtonAddressKeyRing(private val keys: ProtonKeys) {
    fun unlock(
        addressKeys: List<ProtonAddressKey>,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ProtonDecryptedAddressKeys {
        val active = addressKeys.filter { it.active }
        if (active.isEmpty()) {
            throw ProtonKeyException("the address has no active key to unlock")
        }
        val unlocked = active.associate { key ->
            key.keyId to keys.unlockAddressKeyArmored(
                addressKey = key.privateKey,
                encryptedToken = key.token,
                tokenSignature = key.signature,
                accountKey = accountKey,
                password = password,
                keySalt = keySalt,
            )
        }
        return ProtonDecryptedAddressKeys(unlocked)
    }
}
