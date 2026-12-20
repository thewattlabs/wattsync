package wattsync.core.proton

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.crypto.ProtonSrpNative

/**
 * The SRP login as the app reaches it: through the native library, against the exchange
 * `ProtonMail/go-srp` produced.
 */
class ProtonSrpJniTest {
    private val vector = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton-srp.json",
        ).readText(),
    ).jsonObject

    private fun field(name: String): String = vector.getValue(name).jsonPrimitive.content

    private fun base64(name: String): ByteArray = Base64.getDecoder().decode(field(name))

    private fun hexBytes(name: String): ByteArray =
        field(name).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun modulus(): ByteArray = ProtonSrpNative.modulusFromClearSigned(
        field("signedModulus").encodeToByteArray(),
    ) ?: throw AssertionError("the native unwrap returned no modulus")

    private fun login(clientSecret: ByteArray): ByteArray = ProtonSrpNative.login(
        field("password").encodeToByteArray(),
        base64("salt"),
        modulus(),
        base64("serverEphemeral"),
        clientSecret,
    ) ?: throw AssertionError("the native login returned no proofs")

    @Test
    fun theClearSignedModulusUnwrapsToThePublishedValue() {
        assertContentEquals(base64("modulus"), modulus())
    }

    @Test
    fun loginMatchesTheReferenceExchange() {
        val proofs = login(hexBytes("clientSecretHex"))

        assertEquals(FIELD_LEN * 3, proofs.size)
        assertContentEquals(base64("clientEphemeral"), proofs.copyOfRange(0, FIELD_LEN))
        assertContentEquals(base64("clientProof"), proofs.copyOfRange(FIELD_LEN, FIELD_LEN * 2))
        assertContentEquals(
            base64("expectedServerProof"),
            proofs.copyOfRange(FIELD_LEN * 2, FIELD_LEN * 3),
        )
    }

    @Test
    fun aDrawnSecretProducesFreshProofsAndItsOwnServerProof() {
        val first = login(ByteArray(0))
        val second = login(ByteArray(0))

        assertEquals(FIELD_LEN * 3, first.size)
        assertFalse(
            first.contentEquals(second),
            "two logins must not share a client secret",
        )

        val firstServerProof = first.copyOfRange(FIELD_LEN * 2, FIELD_LEN * 3)
        val secondServerProof = second.copyOfRange(FIELD_LEN * 2, FIELD_LEN * 3)
        assertTrue(ProtonSrpNative.serverProofMatches(firstServerProof, firstServerProof.copyOf()))
        assertFalse(ProtonSrpNative.serverProofMatches(firstServerProof, secondServerProof))
    }

    @Test
    fun aModulusThatIsNotThePublishedOneIsRejected() {
        val failure = assertFailsWith<IllegalStateException> {
            ProtonSrpNative.login(
                field("password").encodeToByteArray(),
                base64("salt"),
                ByteArray(FIELD_LEN),
                base64("serverEphemeral"),
                ByteArray(0),
            )
        }
        assertTrue(
            failure.message.orEmpty().contains("SRP modulus"),
            "the failure must say the modulus was refused: ${failure.message}",
        )
    }

    @Test
    fun serverProofComparisonRejectsAnyDifference() {
        val expected = login(hexBytes("clientSecretHex"))
            .copyOfRange(FIELD_LEN * 2, FIELD_LEN * 3)

        assertTrue(ProtonSrpNative.serverProofMatches(expected, expected.copyOf()))

        val altered = expected.copyOf()
        altered[0] = (altered[0].toInt() xor 0x01).toByte()
        assertFalse(ProtonSrpNative.serverProofMatches(expected, altered))

        assertFalse(
            ProtonSrpNative.serverProofMatches(expected, expected.copyOfRange(0, FIELD_LEN - 1)),
            "a proof of another length must not match",
        )
    }

    private companion object {
        const val FIELD_LEN = 256
    }
}
