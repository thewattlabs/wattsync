package wattsync.core.proton

/**
 * One address whose keys are unlocked, with the metadata the Drive SDK's resolver asks for.
 *
 * The decrypted keys live in [keys] and are zeroed when the owning [ProtonUnlockedAccount] is closed.
 */
class ProtonUnlockedAddress(
    val addressId: String,
    val email: String,
    val order: Int,
    val keys: ProtonDecryptedAddressKeys,
    val status: ProtonAddressStatus = ProtonAddressStatus.ENABLED,
    val keyMetadata: List<ProtonAddressKey> = emptyList(),
) {
    /** The metadata of one unlocked key, which the Drive SDK's `Address.Key` is built from. */
    fun metadata(keyId: String): ProtonAddressKey? = keyMetadata.find { it.keyId == keyId }
}

/** An address whose keys could not be unlocked, kept so the caller can say which one and why. */
class ProtonUnusableAddress(
    val addressId: String,
    val email: String,
    val reason: String,
)

/**
 * The unlocked key material of an account: the addresses the Drive SDK can read, in Proton's order.
 *
 * An address that cannot be unlocked does not abort the account, because the account key has already
 * proven the password and a single pending-deletion key says nothing about the others. It lands in
 * [unusable] instead, so a caller reports "this address is unreadable" rather than failing a login that
 * in fact succeeded.
 */
class ProtonUnlockedAccount(
    val accountKeyId: String,
    val addresses: List<ProtonUnlockedAddress>,
    val unusable: List<ProtonUnusableAddress>,
) : AutoCloseable {

    /** The address to use when a caller does not name one: Proton's own lowest-order address. */
    fun defaultAddress(): ProtonUnlockedAddress =
        addresses.minByOrNull { it.order }
            ?: throw ProtonKeyException("the account has no address whose keys could be unlocked")

    fun address(addressId: String): ProtonUnlockedAddress =
        addresses.find { it.addressId == addressId }
            ?: throw ProtonKeyException("no unlocked address $addressId")

    override fun close() {
        addresses.forEach { it.keys.close() }
    }
}

/**
 * Joins what `/core/v4/keys`, `/core/v4/keys/salts` and `/core/v4/addresses` return into unlocked key
 * material.
 *
 * The joining is the point: a key is useless without the salt of the same id, and an address key is
 * unlocked *through* the account key it belongs to. So the account key is chosen, its salt found by id,
 * the password checked against it once, and only then are the address keys unlocked — a wrong password
 * therefore fails here with one clear error instead of once per address.
 *
 * The account key is preferred as `active` and `primary`, falling back to any active key: Proton keeps a
 * primary key for new signatures and can leave older keys active for the material already encrypted
 * under them, so "primary" is a preference, not a guarantee.
 */
class ProtonAccountKeys(
    private val keys: ProtonKeys,
    private val addressKeyRing: ProtonAddressKeyRing = ProtonAddressKeyRing(keys),
) {
    fun unlock(
        userKeys: List<ProtonUserKey>,
        keySalts: List<ProtonKeySalt>,
        addresses: List<ProtonAddress>,
        password: ByteArray,
    ): ProtonUnlockedAccount {
        val accountKey = userKeys.find { it.active && it.primary }
            ?: userKeys.find { it.active }
            ?: throw ProtonKeyException("the account has no active key to unlock it with")
        val salt = keySalts.find { it.keyId == accountKey.keyId }?.salt
            ?: throw ProtonKeyException(
                "no key salt for account key ${accountKey.keyId}, so its passphrase cannot be derived",
            )

        val fingerprint = keys.unlockAccountKey(accountKey.armoredPrivateKey, password, salt)
        if (fingerprint.isBlank()) {
            throw ProtonKeyException("account key ${accountKey.keyId} unlocked to no fingerprint")
        }

        val unlocked = mutableListOf<ProtonUnlockedAddress>()
        val unusable = mutableListOf<ProtonUnusableAddress>()
        addresses.forEach { address ->
            try {
                unlocked += ProtonUnlockedAddress(
                    addressId = address.addressId,
                    email = address.email,
                    order = address.order,
                    status = address.status,
                    keyMetadata = address.keys,
                    keys = addressKeyRing.unlock(
                        addressKeys = address.keys,
                        accountKey = accountKey.armoredPrivateKey,
                        password = password,
                        keySalt = salt,
                    ),
                )
            } catch (e: ProtonKeyException) {
                unusable += ProtonUnusableAddress(
                    addressId = address.addressId,
                    email = address.email,
                    reason = e.message ?: "the address keys could not be unlocked",
                )
            }
        }

        return ProtonUnlockedAccount(accountKey.keyId, unlocked, unusable)
    }
}
