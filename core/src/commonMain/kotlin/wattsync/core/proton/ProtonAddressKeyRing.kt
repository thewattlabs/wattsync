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
)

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
