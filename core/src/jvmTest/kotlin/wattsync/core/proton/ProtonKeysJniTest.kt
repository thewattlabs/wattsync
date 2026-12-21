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
 * The account-key unlock as the app reaches it: through the native library, against a key that
 * Proton's own `gopenpgp` locked with a passphrase `go-srp` derived.
 */
class ProtonKeysJniTest {
    private val keys = JniProtonKeys()

    private val vector = vector("user-key.json")
    private val addressVector = vector("address-key.json")

    private fun vector(name: String) = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/$name",
        ).readText(),
    ).jsonObject

    private fun field(name: String): String = vector.getValue(name).jsonPrimitive.content

    private fun addressField(name: String): String =
        addressVector.getValue(name).jsonPrimitive.content

    private fun keySalt(): ByteArray = Base64.getDecoder().decode(field("keySalt"))

    private fun addressKeySalt(): ByteArray =
        Base64.getDecoder().decode(addressField("keySalt"))

    @Test
    fun theAccountKeyUnlocksToTheFingerprintTheReferenceReports() {
        val fingerprint = keys.unlockAccountKey(
            field("lockedPrivateKey").encodeToByteArray(),
            field("password").encodeToByteArray(),
            keySalt(),
        )

        assertEquals(field("fingerprintHex"), fingerprint)
    }

    @Test
    fun aWrongPasswordFailsWithoutClaimingTheKeyIsMalformed() {
        val failure = assertFailsWith<ProtonKeyException> {
            keys.unlockAccountKey(
                field("lockedPrivateKey").encodeToByteArray(),
                "correct horse battery staple".encodeToByteArray(),
                keySalt(),
            )
        }

        assertTrue(
            failure.message.orEmpty().contains("passphrase"),
            "the failure must point at the passphrase: ${failure.message}",
        )
    }

    @Test
    fun aSaltOfTheWrongSizeIsRefused() {
        val failure = assertFailsWith<ProtonKeyException> {
            keys.unlockAccountKey(
                field("lockedPrivateKey").encodeToByteArray(),
                field("password").encodeToByteArray(),
                ByteArray(8),
            )
        }

        assertTrue(
            failure.message.orEmpty().contains("key salt"),
            "the failure must name the salt: ${failure.message}",
        )
    }

    @Test
    fun theAddressKeyUnlocksThroughTheTokenTheAccountKeyHolds() {
        val fingerprint = keys.unlockAddressKey(
            addressField("addressKey").encodeToByteArray(),
            addressField("encryptedToken").encodeToByteArray(),
            addressField("tokenSignature").encodeToByteArray(),
            addressField("accountKey").encodeToByteArray(),
            addressField("password").encodeToByteArray(),
            addressKeySalt(),
        )

        assertEquals(addressField("addressFingerprint"), fingerprint)
    }

    @Test
    fun aTokenSignedOverSomethingElseNeverBecomesAPassphrase() {
        val failure = assertFailsWith<ProtonKeyException> {
            keys.unlockAddressKey(
                addressField("addressKey").encodeToByteArray(),
                addressField("encryptedToken").encodeToByteArray(),
                addressField("wrongSignature").encodeToByteArray(),
                addressField("accountKey").encodeToByteArray(),
                addressField("password").encodeToByteArray(),
                addressKeySalt(),
            )
        }

        assertTrue(
            failure.message.orEmpty().contains("not signed by the account key"),
            "the failure must say the signature did not verify: ${failure.message}",
        )
    }

    @Test
    fun theKeyRingUnlocksTheAddressAndZeroesItOnClose() {
        val ring = ProtonAddressKeyRing(keys)
        val addressKeys = listOf(
            ProtonAddressKey(
                keyId = "key-1",
                active = true,
                privateKey = addressField("addressKey").encodeToByteArray(),
                token = addressField("encryptedToken").encodeToByteArray(),
                signature = addressField("tokenSignature").encodeToByteArray(),
            ),
        )

        val unlocked = ring.unlock(
            addressKeys = addressKeys,
            accountKey = addressField("accountKey").encodeToByteArray(),
            password = addressField("password").encodeToByteArray(),
            keySalt = addressKeySalt(),
        )

        val armored = unlocked.privateKey("key-1")
        assertTrue(
            armored.decodeToString().startsWith("-----BEGIN PGP PRIVATE KEY BLOCK-----"),
            "the SDK is handed an armored private key",
        )
        assertTrue(armored.any { it != 0.toByte() }, "the key is there before close")

        unlocked.close()

        assertTrue(
            armored.all { it == 0.toByte() },
            "close zeroes the key material it handed out",
        )
    }

    @Test
    fun anAddressWithoutAnActiveKeyIsRefusedRatherThanAnsweredEmpty() {
        val ring = ProtonAddressKeyRing(keys)
        val inactive = listOf(
            ProtonAddressKey(
                keyId = "key-1",
                active = false,
                privateKey = addressField("addressKey").encodeToByteArray(),
                token = addressField("encryptedToken").encodeToByteArray(),
                signature = addressField("tokenSignature").encodeToByteArray(),
            ),
        )

        val failure = assertFailsWith<ProtonKeyException> {
            ring.unlock(
                addressKeys = inactive,
                accountKey = addressField("accountKey").encodeToByteArray(),
                password = addressField("password").encodeToByteArray(),
                keySalt = addressKeySalt(),
            )
        }

        assertTrue(
            failure.message.orEmpty().contains("no active key"),
            "the failure must say why there is nothing to unlock: ${failure.message}",
        )
    }
}
