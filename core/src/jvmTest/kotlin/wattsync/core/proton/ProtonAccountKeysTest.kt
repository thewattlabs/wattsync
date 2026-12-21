package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Records what the join asked the native side for, and answers without a native library so the joining
 * itself can be tested on its own. The unlocks are measured against gopenpgp in the vector tests.
 */
private class FakeProtonKeys(
    private val accountFingerprint: String = "account-fingerprint",
    private val refuse: Set<String> = emptySet(),
) : ProtonKeys {
    val accountCalls = mutableListOf<ByteArray>()
    val addressCalls = mutableListOf<String>()
    var passwordSeen: ByteArray? = null

    override fun unlockAccountKey(
        lockedArmor: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): String {
        accountCalls += lockedArmor
        passwordSeen = password
        return accountFingerprint
    }

    override fun unlockAddressKey(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): String = throw AssertionError("the joining asks for armored keys, not fingerprints")

    override fun unlockAddressKeyArmored(
        addressKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
        accountKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ByteArray {
        val keyName = addressKey.decodeToString()
        if (keyName in refuse) {
            throw ProtonKeyException("the token of $keyName does not match its signature")
        }
        addressCalls += keyName
        return "unlocked:$keyName".encodeToByteArray()
    }
}

class ProtonAccountKeysTest {
    private val password = "abc123".encodeToByteArray()
    private val salt = ByteArray(16) { it.toByte() }

    private fun userKey(id: String, primary: Boolean, active: Boolean) = ProtonUserKey(
        keyId = id,
        armoredPrivateKey = "-----BEGIN PGP PRIVATE KEY BLOCK-----$id".encodeToByteArray(),
        primary = primary,
        active = active,
    )

    private fun addressKey(id: String, active: Boolean = true) = ProtonAddressKey(
        keyId = id,
        active = active,
        privateKey = "-----BEGIN PGP PRIVATE KEY BLOCK-----$id".encodeToByteArray(),
        token = "-----BEGIN PGP MESSAGE-----$id".encodeToByteArray(),
        signature = "-----BEGIN PGP SIGNATURE-----$id".encodeToByteArray(),
    )

    private fun address(id: String, order: Int, vararg keys: ProtonAddressKey) = ProtonAddress(
        addressId = id,
        email = "$id@example.com",
        order = order,
        keys = keys.toList(),
    )

    @Test
    fun theActivePrimaryKeyIsChosenAndItsOwnSaltUnlocksIt() {
        val keys = FakeProtonKeys()
        val accountKeys = ProtonAccountKeys(keys)

        val account = accountKeys.unlock(
            userKeys = listOf(
                userKey("key-old", primary = false, active = true),
                userKey("key-primary", primary = true, active = true),
            ),
            keySalts = listOf(
                ProtonKeySalt("key-old", ByteArray(16) { 1 }),
                ProtonKeySalt("key-primary", salt),
            ),
            addresses = listOf(address("address-1", 1, addressKey("akey-1"))),
            password = password,
        )

        assertEquals("key-primary", account.accountKeyId)
        assertEquals(
            listOf("-----BEGIN PGP PRIVATE KEY BLOCK-----key-primary"),
            keys.accountCalls.map { it.decodeToString() },
        )
        assertContentEquals(password, keys.passwordSeen)
        assertEquals(listOf("-----BEGIN PGP PRIVATE KEY BLOCK-----akey-1"), keys.addressCalls)
        assertEquals("address-1", account.addresses.single().addressId)
        assertEquals("address-1@example.com", account.addresses.single().email)
    }

    @Test
    fun aPrimaryKeyThatIsInactiveLosesToAnActiveOneWithoutBeingSkipped() {
        val keys = FakeProtonKeys()
        val accountKeys = ProtonAccountKeys(keys)

        val account = accountKeys.unlock(
            userKeys = listOf(
                userKey("key-primary", primary = true, active = false),
                userKey("key-active", primary = false, active = true),
            ),
            keySalts = listOf(ProtonKeySalt("key-active", salt)),
            addresses = emptyList(),
            password = password,
        )

        assertEquals("key-active", account.accountKeyId)
    }

    @Test
    fun aKeyWithoutItsSaltFailsBeforeAnyUnlockIsAttempted() {
        val keys = FakeProtonKeys()
        val accountKeys = ProtonAccountKeys(keys)

        val failure = assertFailsWith<ProtonKeyException> {
            accountKeys.unlock(
                userKeys = listOf(userKey("key-1", primary = true, active = true)),
                keySalts = listOf(ProtonKeySalt("key-other", salt)),
                addresses = emptyList(),
                password = password,
            )
        }

        assertTrue(failure.message!!.contains("key-1"))
        assertEquals(0, keys.accountCalls.size)
    }

    @Test
    fun anAccountWithNoActiveKeyIsReportedRatherThanSilentlySkipped() {
        val accountKeys = ProtonAccountKeys(FakeProtonKeys())

        val failure = assertFailsWith<ProtonKeyException> {
            accountKeys.unlock(
                userKeys = listOf(userKey("key-1", primary = true, active = false)),
                keySalts = listOf(ProtonKeySalt("key-1", salt)),
                addresses = emptyList(),
                password = password,
            )
        }

        assertTrue(failure.message!!.contains("no active key"))
    }

    @Test
    fun anAddressThatFailsToUnlockIsKeptAsideSoTheOthersStillWork() {
        val keys = FakeProtonKeys(
            refuse = setOf("-----BEGIN PGP PRIVATE KEY BLOCK-----akey-broken"),
        )
        val accountKeys = ProtonAccountKeys(keys)

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(
                address("address-1", 1, addressKey("akey-1")),
                address("address-2", 2, addressKey("akey-broken")),
            ),
            password = password,
        )

        assertEquals(listOf("address-1"), account.addresses.map { it.addressId })
        assertEquals(listOf("address-2"), account.unusable.map { it.addressId })
        assertTrue(account.unusable.single().reason.contains("signature"))
        assertEquals("address-1", account.defaultAddress().addressId)
    }

    @Test
    fun theDefaultAddressIsTheLowestOrderOneAndAnUnknownIdIsAnError() {
        val accountKeys = ProtonAccountKeys(FakeProtonKeys())

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(
                address("address-z", 9, addressKey("akey-z")),
                address("address-a", 2, addressKey("akey-a")),
            ),
            password = password,
        )

        assertEquals("address-a", account.defaultAddress().addressId)
        assertEquals("address-z", account.address("address-z").addressId)
        assertFailsWith<ProtonKeyException> { account.address("address-missing") }
    }

    @Test
    fun anAddressWithoutAnActiveKeyIsUnusableRatherThanUnlockedWithNothing() {
        val keys = FakeProtonKeys()
        val accountKeys = ProtonAccountKeys(keys)

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(address("address-1", 1, addressKey("akey-1", active = false))),
            password = password,
        )

        assertEquals(0, account.addresses.size)
        assertEquals(listOf("address-1"), account.unusable.map { it.addressId })
        assertEquals(0, keys.addressCalls.size)
    }
}
