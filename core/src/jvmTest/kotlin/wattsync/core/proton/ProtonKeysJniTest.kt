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

    private val vector = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/user-key.json",
        ).readText(),
    ).jsonObject

    private fun field(name: String): String = vector.getValue(name).jsonPrimitive.content

    private fun keySalt(): ByteArray = Base64.getDecoder().decode(field("keySalt"))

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
}
