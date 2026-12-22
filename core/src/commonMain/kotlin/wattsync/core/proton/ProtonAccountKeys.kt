package wattsync.core.proton

/**
 * One address key that has been unlocked, named by the handle the keyring holds it under.
 *
 * [fingerprint] is what says which key it is — the same value Proton's own clients print — and [keyId] is what
 * `/core/v4/addresses` calls it. Neither is key material: the key itself is in the keyring and reachable only through
 * [handle], which is what a signature check takes.
 */
class ProtonUnlockedAddressKey(
    val keyId: String,
    val handle: ProtonKeyHandle,
    val fingerprint: String,
)

/**
 * One address whose keys are unlocked.
 *
 * The keys live in the keyring under [keys], and [keyMetadata] is the server's own record of all of them, including
 * the inactive ones that were not unlocked — so a caller can say which key it holds and whether the address still has
 * one the service considers current.
 */
class ProtonUnlockedAddress(
    val addressId: String,
    val email: String,
    val order: Int,
    val keys: List<ProtonUnlockedAddressKey>,
    val status: ProtonAddressStatus = ProtonAddressStatus.ENABLED,
    val keyMetadata: List<ProtonAddressKey> = emptyList(),
) {
    /** The metadata of one key, which for an unlocked one sits beside its handle. */
    fun metadata(keyId: String): ProtonAddressKey? = keyMetadata.find { it.keyId == keyId }

    /** The unlocked key the Core API calls [keyId], or a refusal naming it. */
    fun key(keyId: String): ProtonUnlockedAddressKey =
        keys.find { it.keyId == keyId }
            ?: throw ProtonKeyException("the address has no unlocked key $keyId")
}

/** An address whose keys could not be unlocked, kept so the caller can say which one and why. */
class ProtonUnusableAddress(
    val addressId: String,
    val email: String,
    val reason: String,
)

/**
 * The unlocked keys of an account: the addresses that could be read, in Proton's order.
 *
 * Nothing here is key material. The account key and each address key are handles into the owning keyring, which is
 * where the decrypted keys stay, and [close] retires every handle this object opened so that a caller unwinds a login
 * in one step rather than handle by handle.
 *
 * An address that cannot be unlocked does not abort the account, because the account key has already proven the
 * password and a single pending-deletion key says nothing about the others. It lands in [unusable] instead, so a caller
 * reports "this address is unreadable" rather than failing a login that in fact succeeded.
 */
class ProtonUnlockedAccount(
    private val keyring: ProtonKeyring,
    val accountKeyId: String,
    val accountKey: ProtonKeyHandle,
    val accountFingerprint: String,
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
        addresses.forEach { address -> address.keys.forEach { keyring.close(it.handle) } }
        keyring.close(accountKey)
    }
}

/**
 * Joins what `/core/v4/keys`, `/core/v4/keys/salts` and `/core/v4/addresses` return into an account the keyring holds.
 *
 * The joining is the point: a key is useless without the salt of the same id, and an address key is unlocked *through*
 * the account key it belongs to. So the account key is chosen, its salt found by id, the password checked against it
 * once, and only then are the address keys unlocked — a wrong password therefore fails here with one clear error
 * instead of once per address.
 *
 * The account key is preferred as `active` and `primary`, falling back to any active key: Proton keeps a primary key for
 * new signatures and can leave older keys active for the material already encrypted under them, so "primary" is a
 * preference, not a guarantee.
 *
 * Inactive address keys are skipped: the service keeps them for old signatures, and a signature check that accepted one
 * would be checking against a key the address no longer uses. An address with no active key is unusable rather than
 * unlocked with nothing, because "no key" and "not unlocked" must not look the same to the caller.
 */
class ProtonAccountKeys(private val keyring: ProtonKeyring) {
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

        val account = keyring.unlockAccount(accountKey.armoredPrivateKey, password, salt)
        val fingerprint = keyring.fingerprint(account)
        if (fingerprint.isBlank()) {
            throw ProtonKeyException("account key ${accountKey.keyId} unlocked to no fingerprint")
        }

        val unlocked = mutableListOf<ProtonUnlockedAddress>()
        val unusable = mutableListOf<ProtonUnusableAddress>()
        addresses.forEach { address ->
            val active = address.keys.filter { it.active }
            if (active.isEmpty()) {
                unusable += ProtonUnusableAddress(
                    addressId = address.addressId,
                    email = address.email,
                    reason = "the address has no active key to unlock",
                )
                return@forEach
            }

            val keys = mutableListOf<ProtonUnlockedAddressKey>()
            val reason = try {
                active.forEach { key ->
                    val handle = keyring.unlockAddressKey(
                        account = account,
                        lockedKey = key.privateKey,
                        encryptedToken = key.token,
                        tokenSignature = key.signature,
                    )
                    keys += ProtonUnlockedAddressKey(key.keyId, handle, keyring.fingerprint(handle))
                }
                null
            } catch (e: ProtonKeyException) {
                keys.forEach { keyring.close(it.handle) }
                e.message ?: "the address keys could not be unlocked"
            }

            if (reason != null) {
                unusable += ProtonUnusableAddress(address.addressId, address.email, reason)
                return@forEach
            }

            unlocked += ProtonUnlockedAddress(
                addressId = address.addressId,
                email = address.email,
                order = address.order,
                keys = keys.toList(),
                status = address.status,
                keyMetadata = address.keys,
            )
        }

        return ProtonUnlockedAccount(
            keyring = keyring,
            accountKeyId = accountKey.keyId,
            accountKey = account,
            accountFingerprint = fingerprint,
            addresses = unlocked,
            unusable = unusable,
        )
    }
}
