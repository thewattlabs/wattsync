package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A keyring that answers handles without a native library, so the joining itself can be tested on its own.
 *
 * It refuses the calls the join never makes rather than answering them, because a fake that quietly succeeds at
 * everything would pass a test that no longer describes what the caller does.
 */
private class FakeProtonKeyring(
    private val accountFingerprint: String = "account-fingerprint",
    private val refuse: Set<String> = emptySet(),
) : ProtonKeyring {
    val accountCalls = mutableListOf<String>()
    val addressCalls = mutableListOf<String>()
    val closed = mutableListOf<ProtonKeyHandle>()
    var passwordSeen: ByteArray? = null
    var saltSeen: ByteArray? = null
    private var next = 1L

    override fun unlockAccount(
        lockedKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ProtonKeyHandle {
        accountCalls += lockedKey.decodeToString()
        passwordSeen = password
        saltSeen = keySalt
        return ProtonKeyHandle(next++)
    }

    override fun unlockAddressKey(
        account: ProtonKeyHandle,
        lockedKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
    ): ProtonKeyHandle {
        val name = lockedKey.decodeToString()
        if (name in refuse) {
            throw ProtonKeyException("the token of $name is not signed by the account key")
        }
        addressCalls += name
        return ProtonKeyHandle(next++)
    }

    override fun fingerprint(handle: ProtonKeyHandle): String =
        if (handle.value == 1L) accountFingerprint else "fingerprint-${handle.value}"

    override fun close(handle: ProtonKeyHandle): Boolean = closed.add(handle)

    override fun unlock(lockedKey: ByteArray, passphrase: ByteArray): ProtonKeyHandle =
        throw AssertionError("the joining unlocks through unlockAccount")

    override fun unlockChild(
        parent: ProtonKeyHandle,
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        signer: ProtonKeyHandle,
    ): ProtonKeyHandle = throw AssertionError("the joining never unlocks a share key")

    override fun decryptName(
        parent: ProtonKeyHandle,
        encryptedName: ByteArray,
        signer: ProtonKeyHandle,
    ): String = throw AssertionError("the joining never decrypts a name")

    override fun unwrapContentKey(node: ProtonKeyHandle, contentKeyPacket: String): ProtonContentKey =
        throw AssertionError("the joining never unwraps a content key")

    override fun decryptXattr(
        node: ProtonKeyHandle,
        encryptedXattr: ByteArray,
        signer: ProtonKeyHandle,
    ): ProtonExtendedAttributes = throw AssertionError("the joining never decrypts attributes")

    override fun encryptXattr(
        node: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        attributes: ProtonExtendedAttributes,
    ): ByteArray = throw AssertionError("the joining never seals attributes")

    override fun lookupHash(
        folder: ProtonKeyHandle,
        encryptedHashKey: ByteArray,
        name: String,
    ): String = throw AssertionError("the joining never hashes a name")

    override fun verifyBlock(declaredDigest: String, encrypted: ByteArray): Boolean =
        throw AssertionError("the joining never checks a block")

    override fun moveNode(
        oldParent: ProtonKeyHandle,
        newParent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        name: String,
    ): ProtonMoveTarget = throw AssertionError("the joining never moves a node")

    override fun blockDigest(encrypted: ByteArray): String =
        throw AssertionError("the joining never digests a block")

    override fun contentDigest(plaintext: ByteArray): String =
        throw AssertionError("the joining never digests a file")

    override fun verifyManifest(
        signer: ProtonKeyHandle,
        digests: List<String>,
        signature: ByteArray,
    ): Unit = throw AssertionError("the joining never verifies a manifest")

    override fun signManifest(signer: ProtonKeyHandle, digests: List<String>): ByteArray =
        throw AssertionError("the joining never signs a manifest")

    override fun blockSignature(
        signer: ProtonKeyHandle,
        fileKey: ProtonKeyHandle,
        plaintext: ByteArray,
    ): ByteArray = throw AssertionError("the joining never signs a block")

    override fun contentDigestStream(): ProtonContentDigest =
        throw AssertionError("the joining never digests a file")

    override fun verificationToken(contentKeyPacket: String, encrypted: ByteArray): ByteArray =
        throw AssertionError("the joining never makes a verification token")

    override fun newNode(
        parent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        name: String,
    ): ProtonNewNode = throw AssertionError("the joining never creates a node")

    override fun newFolder(
        parent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        name: String,
    ): ProtonNewFolder = throw AssertionError("the joining never creates a folder")

    override fun newFile(
        parent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        name: String,
    ): ProtonNewFile = throw AssertionError("the joining never creates a file")

    override fun publicKeyArmor(handle: ProtonKeyHandle): ByteArray =
        throw AssertionError("the joining never asks for a public key")

    override val handleCount: Int
        get() = (next - 1).toInt()

    override fun close() = Unit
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
        val ring = FakeProtonKeyring()
        val accountKeys = ProtonAccountKeys(ring)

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
            ring.accountCalls,
        )
        assertEquals(password.toList(), ring.passwordSeen?.toList())
        assertEquals(salt.toList(), ring.saltSeen?.toList())
        assertEquals(listOf("-----BEGIN PGP PRIVATE KEY BLOCK-----akey-1"), ring.addressCalls)
        assertEquals("account-fingerprint", account.accountFingerprint)
        assertEquals("address-1", account.addresses.single().addressId)
        assertEquals("address-1@example.com", account.addresses.single().email)
    }

    @Test
    fun anAddressKeyIsNamedByItsHandleAndNotByItsMaterial() {
        val ring = FakeProtonKeyring()
        val accountKeys = ProtonAccountKeys(ring)

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(address("address-1", 1, addressKey("akey-1"))),
            password = password,
        )

        val key = account.addresses.single().key("akey-1")
        assertEquals("akey-1", key.keyId)
        assertNotEquals(account.accountKey.value, key.handle.value)
        assertEquals("fingerprint-${key.handle.value}", key.fingerprint)
        assertEquals("akey-1", account.addresses.single().metadata("akey-1")?.keyId)
        assertEquals(
            "akey-1",
            account.addresses.single().keyMetadata.single().keyId,
        )
    }

    @Test
    fun aPrimaryKeyThatIsInactiveLosesToAnActiveOneWithoutBeingSkipped() {
        val ring = FakeProtonKeyring()
        val accountKeys = ProtonAccountKeys(ring)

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
        val ring = FakeProtonKeyring()
        val accountKeys = ProtonAccountKeys(ring)

        val failure = assertFailsWith<ProtonKeyException> {
            accountKeys.unlock(
                userKeys = listOf(userKey("key-1", primary = true, active = true)),
                keySalts = listOf(ProtonKeySalt("key-other", salt)),
                addresses = emptyList(),
                password = password,
            )
        }

        assertTrue(failure.message!!.contains("key-1"))
        assertEquals(0, ring.accountCalls.size)
    }

    @Test
    fun anAccountWithNoActiveKeyIsReportedRatherThanSilentlySkipped() {
        val accountKeys = ProtonAccountKeys(FakeProtonKeyring())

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
    fun anAddressThatFailsToUnlockIsKeptAsideAndItsOpenedHandlesAreClosed() {
        val ring = FakeProtonKeyring(
            refuse = setOf("-----BEGIN PGP PRIVATE KEY BLOCK-----akey-broken"),
        )
        val accountKeys = ProtonAccountKeys(ring)

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(
                address("address-1", 1, addressKey("akey-1")),
                address("address-2", 2, addressKey("akey-ok"), addressKey("akey-broken")),
            ),
            password = password,
        )

        assertEquals(listOf("address-1"), account.addresses.map { it.addressId })
        assertEquals(listOf("address-2"), account.unusable.map { it.addressId })
        assertTrue(account.unusable.single().reason.contains("not signed by the account key"))
        assertEquals("address-1", account.defaultAddress().addressId)
        assertEquals(
            listOf(3L),
            ring.closed.map { it.value },
            "the handle the half-unlocked address did get is closed again",
        )
    }

    @Test
    fun theDefaultAddressIsTheLowestOrderOneAndAnUnknownIdIsAnError() {
        val accountKeys = ProtonAccountKeys(FakeProtonKeyring())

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
        assertFailsWith<ProtonKeyException> { account.address("address-a").key("akey-z") }
    }

    @Test
    fun anAddressWithoutAnActiveKeyIsUnusableRatherThanUnlockedWithNothing() {
        val ring = FakeProtonKeyring()
        val accountKeys = ProtonAccountKeys(ring)

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(address("address-1", 1, addressKey("akey-1", active = false))),
            password = password,
        )

        assertEquals(0, account.addresses.size)
        assertEquals(listOf("address-1"), account.unusable.map { it.addressId })
        assertEquals(0, ring.addressCalls.size)
    }

    @Test
    fun closingTheAccountRetiresEveryHandleItOpened() {
        val ring = FakeProtonKeyring()
        val accountKeys = ProtonAccountKeys(ring)

        val account = accountKeys.unlock(
            userKeys = listOf(userKey("key-1", primary = true, active = true)),
            keySalts = listOf(ProtonKeySalt("key-1", salt)),
            addresses = listOf(
                address("address-1", 1, addressKey("akey-1"), addressKey("akey-2")),
                address("address-2", 2, addressKey("akey-3")),
            ),
            password = password,
        )

        assertEquals(0, ring.closed.size)
        account.close()
        assertEquals(
            listOf(1L, 2L, 3L, 4L),
            ring.closed.map { it.value }.sorted(),
            "the account key and all three address keys",
        )
    }
}
