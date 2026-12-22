package wattsync.core.proton

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The account and address unlock as the app reaches it: through the native library, against keys that
 * Proton's own `gopenpgp` locked with a passphrase `go-srp` derived.
 */
class ProtonAccountKeysJniTest {
    private val userVector = vector("user-key.json")
    private val addressVector = vector("address-key.json")

    private fun vector(name: String) = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/$name",
        ).readText(),
    ).jsonObject

    private fun userField(name: String): String = userVector.getValue(name).jsonPrimitive.content

    private fun addressField(name: String): String =
        addressVector.getValue(name).jsonPrimitive.content

    private fun userSalt(): ByteArray = Base64.getDecoder().decode(userField("keySalt"))

    private fun addressSalt(): ByteArray = Base64.getDecoder().decode(addressField("keySalt"))

    @Test
    fun theAccountKeyUnlocksToTheFingerprintTheReferenceReports() {
        JniProtonKeyring().use { ring ->
            val account = ring.unlockAccount(
                userField("lockedPrivateKey").encodeToByteArray(),
                userField("password").encodeToByteArray(),
                userSalt(),
            )

            assertEquals(userField("fingerprintHex"), ring.fingerprint(account))
            assertEquals(1, ring.handleCount)
        }
    }

    @Test
    fun aWrongPasswordFailsWithoutClaimingTheKeyIsMalformed() {
        JniProtonKeyring().use { ring ->
            val failure = assertFailsWith<ProtonKeyException> {
                ring.unlockAccount(
                    userField("lockedPrivateKey").encodeToByteArray(),
                    "correct horse battery staple".encodeToByteArray(),
                    userSalt(),
                )
            }

            assertTrue(
                failure.message.orEmpty().contains("passphrase"),
                "the failure must point at the passphrase: ${failure.message}",
            )
            assertEquals(0, ring.handleCount, "a refused unlock leaves no key behind")
        }
    }

    @Test
    fun aSaltOfTheWrongSizeIsRefused() {
        JniProtonKeyring().use { ring ->
            val failure = assertFailsWith<ProtonKeyException> {
                ring.unlockAccount(
                    userField("lockedPrivateKey").encodeToByteArray(),
                    userField("password").encodeToByteArray(),
                    ByteArray(8),
                )
            }

            assertTrue(
                failure.message.orEmpty().contains("key salt"),
                "the failure must name the salt: ${failure.message}",
            )
        }
    }

    @Test
    fun theAddressKeyUnlocksThroughTheTokenTheAccountKeyHolds() {
        JniProtonKeyring().use { ring ->
            val account = ring.unlockAccount(
                addressField("accountKey").encodeToByteArray(),
                addressField("password").encodeToByteArray(),
                addressSalt(),
            )
            assertEquals(addressField("accountFingerprint"), ring.fingerprint(account))

            val address = ring.unlockAddressKey(
                account = account,
                lockedKey = addressField("addressKey").encodeToByteArray(),
                encryptedToken = addressField("encryptedToken").encodeToByteArray(),
                tokenSignature = addressField("tokenSignature").encodeToByteArray(),
            )

            assertEquals(addressField("addressFingerprint"), ring.fingerprint(address))
            assertEquals(2, ring.handleCount)
        }
    }

    @Test
    fun aTokenSignedOverSomethingElseNeverBecomesAPassphrase() {
        JniProtonKeyring().use { ring ->
            val account = ring.unlockAccount(
                addressField("accountKey").encodeToByteArray(),
                addressField("password").encodeToByteArray(),
                addressSalt(),
            )

            val failure = assertFailsWith<ProtonKeyException> {
                ring.unlockAddressKey(
                    account = account,
                    lockedKey = addressField("addressKey").encodeToByteArray(),
                    encryptedToken = addressField("encryptedToken").encodeToByteArray(),
                    tokenSignature = addressField("wrongSignature").encodeToByteArray(),
                )
            }

            assertTrue(
                failure.message.orEmpty().contains("not signed by the account key"),
                "the failure must say the signature did not verify: ${failure.message}",
            )
            assertEquals(1, ring.handleCount, "the refused address key is not kept")
        }
    }
}
