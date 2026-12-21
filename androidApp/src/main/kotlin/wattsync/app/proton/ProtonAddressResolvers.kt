package wattsync.app.proton

import me.proton.drive.sdk.PublicAddressResolver
import me.proton.drive.sdk.UserAddressResolver
import me.proton.drive.sdk.entity.Address
import wattsync.core.proton.ProtonAddressKey
import wattsync.core.proton.ProtonAddressStatus
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonPublicKeysSource
import wattsync.core.proton.ProtonRecipientType
import wattsync.core.proton.ProtonUnlockedAccount
import wattsync.core.proton.ProtonUnlockedAddress
import wattsync.core.spi.BackendException

/**
 * The account half of `ClientHost`: what the Drive SDK asks the host about the signed-in user's own keys.
 *
 * The SDK decrypts everything above an address key itself, but it cannot unlock an address key: the
 * passphrase lives in the key's `Token`, encrypted to the account key, and only the host has that. So this
 * resolver answers with the decrypted keys `ProtonAccountKeys` produced, and with the metadata the SDK
 * needs to choose among them.
 *
 * Two rules make the answers safe:
 *
 * - The keys handed to the SDK are **copies**, wiped once its callback returns. Handing the ring's own
 *   buffers over would let the SDK outlive the wipe, and wiping them would destroy material the ring still
 *   needs for the next call.
 * - Only keys this host can actually answer for are listed in [Address.keys]. A key the SDK is told about
 *   and then cannot get is worse than a key it never sees: the SDK would pick it for encryption and fail
 *   somewhere unrelated.
 */
class ProtonUserAddressResolver(
    private val account: ProtonUnlockedAccount,
) : UserAddressResolver {

    override suspend fun getAddress(id: String): Address = entity(account.address(id))

    override suspend fun getDefaultAddress(): Address = entity(account.defaultAddress())

    override suspend fun <T> getAddressPrimaryPrivateKey(id: String, block: (ByteArray) -> T): T {
        val address = account.address(id)
        val keyId = primaryKeyId(address)
            ?: throw ProtonKeyException("address $id has no unlocked key to answer with")
        return hand(listOf(address.keys.privateKey(keyId))) { block(it.single()) }
    }

    override suspend fun <T> getAddressPrivateKeys(id: String, block: (List<ByteArray>) -> T): T {
        val address = account.address(id)
        return hand(address.keys.keyIds.map { address.keys.privateKey(it) }, block)
    }

    private fun <T> hand(keys: List<ByteArray>, block: (List<ByteArray>) -> T): T {
        val handed = keys.map { it.copyOf() }
        return try {
            block(handed)
        } finally {
            handed.forEach { it.fill(0) }
        }
    }

    /**
     * Prefer the key Proton marks primary, and fall back to the first unlocked one when the primary key is
     * inactive — Proton keeps those for old signatures, and the SDK still needs an index that points at a
     * key it can actually get.
     */
    private fun primaryKeyId(address: ProtonUnlockedAddress): String? {
        val unlocked = address.keys.keyIds
        val primary = address.keyMetadata.find { it.primary && it.keyId in unlocked }
        return primary?.keyId ?: unlocked.firstOrNull()
    }

    private fun entity(address: ProtonUnlockedAddress): Address {
        val unlocked = address.keys.keyIds
        val listed = address.keyMetadata
            .filter { it.keyId in unlocked }
            .ifEmpty { unlocked.map(::unknownMetadata) }
        val primaryIndex = listed.indexOfFirst { it.primary }.takeIf { it >= 0 } ?: 0
        return Address(
            addressId = address.addressId,
            order = address.order,
            emailAddress = address.email,
            status = sdkStatus(address.status),
            keys = listed.map { key ->
                Address.Key(
                    addressId = address.addressId,
                    keyId = key.keyId,
                    active = key.active,
                    allowedForEncryption = key.allowedForEncryption,
                    allowedForVerification = key.allowedForVerification,
                )
            },
            primaryKeyIndex = primaryIndex,
        )
    }

    /**
     * A key the ring unlocked but the metadata list did not describe. It is still answerable, so it is
     * listed as active and usable for both jobs: refusing to encrypt to a key we hold would be the bigger
     * error, and Proton's own clients treat an undescribed active key as usable.
     */
    private fun unknownMetadata(keyId: String) = ProtonAddressKey(
        keyId = keyId,
        active = true,
        privateKey = ByteArray(0),
        token = ByteArray(0),
        signature = ByteArray(0),
        primary = false,
        flags = TRUSTED_FLAG or ACTIVE_FLAG,
    )

    private fun sdkStatus(status: ProtonAddressStatus): Address.Status = when (status) {
        ProtonAddressStatus.ENABLED -> Address.Status.ENABLED
        ProtonAddressStatus.DELETING -> Address.Status.DELETING
        ProtonAddressStatus.DISABLED -> Address.Status.DISABLED
    }

    private companion object {
        const val TRUSTED_FLAG = 1
        const val ACTIVE_FLAG = 2
    }
}

/**
 * The other half of `ClientHost`: what the Drive SDK asks the host about somebody else's keys.
 *
 * `/core/v4/keys?Email=` answers with the public keys of an address, which is what a share has to be
 * encrypted to. Reading it needs the signed-in account's session, which is why it is not a lookup anyone
 * can do: Proton answers only for a caller it has authenticated.
 *
 * Two answers are refused rather than returned:
 *
 * - An address Proton does not call internal has no keys for us to fetch, and an empty list would look like
 *   "this address has no keys" — the SDK would then treat an internal recipient as external, or the other
 *   way round. Sharing with people outside Proton is a separate feature this host does not have.
 * - An internal address Proton returned no keys for cannot be encrypted to, and failing here says so where
 *   the answer came from.
 */
class ProtonPublicAddressResolver(
    private val source: ProtonPublicKeysSource,
    private val sessions: ProtonCoreSessionSource,
) : PublicAddressResolver {

    override suspend fun getAddressPublicKeys(emailAddress: String): List<ByteArray> {
        val answer = source.publicKeys(sessions.coreSession(), emailAddress)
        if (answer.recipientType != ProtonRecipientType.INTERNAL) {
            throw ProtonSharingException(
                "$emailAddress is not a Proton account, so it has no keys here to share to: sharing with " +
                    "addresses outside Proton is not implemented",
            )
        }
        if (answer.keys.isEmpty()) {
            throw ProtonSharingException(
                "Proton returned no public keys for $emailAddress, so a share cannot be encrypted to it",
            )
        }
        return answer.keys
    }
}

/** Why a Proton operation this host cannot do yet was attempted. */
class ProtonSharingException(message: String) : BackendException(message)
