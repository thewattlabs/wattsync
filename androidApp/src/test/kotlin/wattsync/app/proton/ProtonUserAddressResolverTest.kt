package wattsync.app.proton

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import me.proton.drive.sdk.entity.Address
import wattsync.core.proton.ProtonAddressKey
import wattsync.core.proton.ProtonAddressStatus
import wattsync.core.proton.ProtonDecryptedAddressKeys
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonPublicKeys
import wattsync.core.proton.ProtonPublicKeysSource
import wattsync.core.proton.ProtonRecipientType
import wattsync.core.proton.ProtonSession as ProtonAuthSession
import wattsync.core.proton.ProtonUnlockedAccount
import wattsync.core.proton.ProtonUnlockedAddress

/**
 * What the SDK is told about an account's keys, and what it is handed when it asks for them.
 *
 * No SDK client is constructed here: `ProtonDriveSdk` loads the native library when it is touched, and the
 * point of these tests is the host's half of the contract, not the SDK's.
 */
class ProtonUserAddressResolverTest {

    private fun metadata(
        keyId: String,
        primary: Boolean = false,
        active: Boolean = true,
        flags: Int = TRUSTED or ACTIVE,
    ) = ProtonAddressKey(
        keyId = keyId,
        active = active,
        privateKey = "locked-$keyId".encodeToByteArray(),
        token = "token-$keyId".encodeToByteArray(),
        signature = "signature-$keyId".encodeToByteArray(),
        primary = primary,
        flags = flags,
    )

    private fun unlockedAddress(
        addressId: String = "address-1",
        email: String = "one@example.com",
        order: Int = 1,
        status: ProtonAddressStatus = ProtonAddressStatus.ENABLED,
        metadata: List<ProtonAddressKey> = listOf(metadata("akey-1", primary = true)),
        keys: Map<String, ByteArray> = mapOf("akey-1" to "unlocked-akey-1".encodeToByteArray()),
    ) = ProtonUnlockedAddress(
        addressId = addressId,
        email = email,
        order = order,
        status = status,
        keyMetadata = metadata,
        keys = ProtonDecryptedAddressKeys(keys),
    )

    private fun account(vararg addresses: ProtonUnlockedAddress) =
        ProtonUserAddressResolver(ProtonUnlockedAccount("user-key", addresses.toList(), emptyList()))

    @Test
    fun anAddressCarriesTheMetadataTheSdkChoosesKeysBy() {
        val resolver = account(
            unlockedAddress(
                metadata = listOf(
                    metadata("akey-old", primary = false, flags = TRUSTED),
                    metadata("akey-new", primary = true),
                ),
                keys = mapOf(
                    "akey-old" to "unlocked-old".encodeToByteArray(),
                    "akey-new" to "unlocked-new".encodeToByteArray(),
                ),
            ),
        )

        val address: Address = runBlocking { resolver.getAddress("address-1") }

        assertEquals("address-1", address.addressId)
        assertEquals(1, address.order)
        assertEquals("one@example.com", address.emailAddress)
        assertEquals(Address.Status.ENABLED, address.status)
        assertEquals(listOf("akey-old", "akey-new"), address.keys.map { it.keyId })
        assertFalse(address.keys[0].allowedForEncryption)
        assertTrue(address.keys[0].allowedForVerification)
        assertTrue(address.keys[1].allowedForEncryption)
        assertEquals(1, address.primaryKeyIndex)
    }

    @Test
    fun aKeyThatCouldNotBeUnlockedIsNotAdvertisedToTheSdk() {
        val resolver = account(
            unlockedAddress(
                metadata = listOf(metadata("akey-1", primary = true), metadata("akey-active-only")),
                keys = mapOf("akey-1" to "unlocked-1".encodeToByteArray()),
            ),
        )

        val address = runBlocking { resolver.getAddress("address-1") }

        assertEquals(listOf("akey-1"), address.keys.map { it.keyId })
        assertEquals(0, address.primaryKeyIndex)
    }

    @Test
    fun theDefaultAddressIsTheLowestOrderOne() {
        val resolver = account(
            unlockedAddress(addressId = "address-9", order = 9, keys = mapOf("akey-9" to ByteArray(2))),
            unlockedAddress(addressId = "address-2", order = 2, keys = mapOf("akey-2" to ByteArray(2))),
        )

        assertEquals("address-2", runBlocking { resolver.getDefaultAddress() }.addressId)
    }

    @Test
    fun theKeysHandedToTheSdkAreCopiesThatAreWipedAfterwards() {
        val original = "unlocked-akey-1".encodeToByteArray()
        val resolver = account(unlockedAddress(keys = mapOf("akey-1" to original)))
        var seen: ByteArray? = null

        val answer = runBlocking {
            resolver.getAddressPrivateKeys("address-1") { keys ->
                seen = keys.single()
                keys.single().decodeToString()
            }
        }

        assertEquals("unlocked-akey-1", answer)
        assertContentEquals(ByteArray(seen!!.size), seen!!)
        assertEquals("unlocked-akey-1", original.decodeToString())
    }

    @Test
    fun thePrimaryKeyIsTheOneProtonMarksPrimary() {
        val resolver = account(
            unlockedAddress(
                metadata = listOf(metadata("akey-1", primary = false), metadata("akey-2", primary = true)),
                keys = mapOf(
                    "akey-1" to "first".encodeToByteArray(),
                    "akey-2" to "second".encodeToByteArray(),
                ),
            ),
        )

        val handed = runBlocking {
            resolver.getAddressPrimaryPrivateKey("address-1") { it.decodeToString() }
        }

        assertEquals("second", handed)
    }

    @Test
    fun aDisabledAddressKeepsItsStatusRatherThanBeingPresentedAsEnabled() {
        val resolver = account(unlockedAddress(status = ProtonAddressStatus.DISABLED))

        assertEquals(
            Address.Status.DISABLED,
            runBlocking { resolver.getAddress("address-1") }.status,
        )
    }

    @Test
    fun anUnknownAddressIsAnErrorRatherThanAnEmptyAnswer() {
        val resolver = account(unlockedAddress())

        assertFailsWith<ProtonKeyException> { runBlocking { resolver.getAddress("address-missing") } }
        assertFailsWith<ProtonKeyException> {
            runBlocking { resolver.getAddressPrivateKeys("address-missing") { it.size } }
        }
    }

    private fun aSession() = ProtonAuthSession(
        userId = "user-id-1",
        uid = "uid-1",
        accessToken = "access-token-1",
        refreshToken = "refresh-token-1",
        scope = "full",
    )

    private fun publicKeys(
        type: ProtonRecipientType,
        vararg keys: String,
    ) = ProtonPublicAddressResolver(
        object : ProtonPublicKeysSource {
            override suspend fun publicKeys(
                session: ProtonAuthSession,
                email: String,
            ) = ProtonPublicKeys(type, keys.map { it.encodeToByteArray() })
        },
        object : ProtonCoreSessionSource {
            override suspend fun coreSession() = aSession()
        },
    )

    @Test
    fun anotherAddressesKeysArePassedOnAsTheSdkWantsThem() {
        val resolver = publicKeys(
            ProtonRecipientType.INTERNAL,
            "-----BEGIN PGP PUBLIC KEY BLOCK-----p1",
            "-----BEGIN PGP PUBLIC KEY BLOCK-----p2",
        )

        val keys = runBlocking { resolver.getAddressPublicKeys("other@example.com") }

        assertEquals(2, keys.size)
        assertContentEquals(
            "-----BEGIN PGP PUBLIC KEY BLOCK-----p1".encodeToByteArray(),
            keys[0],
        )
    }

    @Test
    fun anAddressOutsideProtonIsRefusedInItsOwnWords() {
        val resolver = publicKeys(ProtonRecipientType.EXTERNAL)

        val failure = assertFailsWith<ProtonSharingException> {
            runBlocking { resolver.getAddressPublicKeys("other@example.com") }
        }

        assertTrue(failure.message!!.contains("other@example.com"))
        assertTrue(failure.message!!.contains("outside Proton"))
    }

    @Test
    fun aRecipientTypeThisHostDoesNotKnowIsRefusedRatherThanTreatedAsInternal() {
        val resolver = publicKeys(ProtonRecipientType.UNKNOWN)

        assertFailsWith<ProtonSharingException> {
            runBlocking { resolver.getAddressPublicKeys("other@example.com") }
        }
    }

    @Test
    fun anInternalAddressWithNoKeysIsRefusedRatherThanAnsweredEmpty() {
        val resolver = publicKeys(ProtonRecipientType.INTERNAL)

        val failure = assertFailsWith<ProtonSharingException> {
            runBlocking { resolver.getAddressPublicKeys("other@example.com") }
        }

        assertTrue(failure.message!!.contains("no public keys"))
    }

    private companion object {
        const val TRUSTED = 1
        const val ACTIVE = 2
    }
}
