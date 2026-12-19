package wattsync.core.filen

import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JniFilenCryptoTest {
    private val crypto = JniFilenCrypto()
    private val vectors = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/filen-official.json",
        ).readText(),
    ).jsonObject

    @Test
    fun authMatchesOfficialVectors() {
        val password = vectors.getValue("password").jsonPrimitive.content
        for (version in listOf(2, 3)) {
            val expected = vectors.getValue("auth$version").jsonObject
            val derived = crypto.deriveAuth(
                password,
                expected.getValue("salt").jsonPrimitive.content,
                version,
            )
            assertEquals(expected.getValue("encryptionKey").jsonPrimitive.content, derived.encryptionKey)
            assertEquals(expected.getValue("derivedPassword").jsonPrimitive.content, derived.derivedPassword)
        }
    }

    @Test
    fun metadataMatchesOfficialVectors() {
        val expected = vectors.getValue("metadata").jsonObject
        val plaintext = expected.getValue("plaintext").jsonPrimitive.content
        for (version in listOf(2, 3)) {
            val key = expected.getValue("v${version}Key").jsonPrimitive.content
            val encrypted = expected.getValue("v$version").jsonPrimitive.content
            assertEquals(plaintext, crypto.decryptMetadata(encrypted, key))
            val nonce = if (version == 2) {
                expected.getValue("v2Nonce").jsonPrimitive.content.encodeToByteArray()
            } else {
                hex(expected.getValue("v3NonceHex").jsonPrimitive.content)
            }
            assertEquals(encrypted, crypto.encryptMetadata(plaintext, key, version, nonce))
        }
    }

    @Test
    fun dataAndHashesMatchOfficialVectors() {
        val expected = vectors.getValue("data").jsonObject
        val plaintext = Base64.getDecoder().decode(expected.getValue("plaintextBase64").jsonPrimitive.content)
        for (version in listOf(2, 3)) {
            val key = expected.getValue("v${version}Key").jsonPrimitive.content
            val encrypted = Base64.getDecoder().decode(expected.getValue("v${version}Base64").jsonPrimitive.content)
            assertContentEquals(plaintext, crypto.decryptData(encrypted, key, version))
            val nonce = if (version == 2) {
                expected.getValue("v2Nonce").jsonPrimitive.content.encodeToByteArray()
            } else {
                hex(expected.getValue("v3NonceHex").jsonPrimitive.content)
            }
            assertContentEquals(encrypted, crypto.encryptData(plaintext, key, version, nonce))
        }
        assertEquals(expected.getValue("sha512").jsonPrimitive.content, crypto.sha512Hex(plaintext))
        assertEquals(expected.getValue("blake3").jsonPrimitive.content, crypto.blake3Hex(plaintext))
    }

    @Test
    fun nameHashesMatchOfficialVectors() {
        val expected = vectors.getValue("names").jsonObject
        val input = expected.getValue("input").jsonPrimitive.content
        assertEquals(expected.getValue("v2").jsonPrimitive.content, crypto.hashName(input, 2))
        assertEquals(
            expected.getValue("v3").jsonPrimitive.content,
            crypto.hashName(input, 3, hex(expected.getValue("v3KeyHex").jsonPrimitive.content)),
        )
    }

    @Test
    fun hmacKeyDerivationMatchesIndependentJavaHkdf() {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val privateKey = generator.generateKeyPair().private as RSAPrivateKey
        val encoded = Base64.getEncoder().encodeToString(privateKey.encoded)

        val actual = crypto.deriveHmacKey(encoded)
        val exponent = privateKey.privateExponent.unsignedBytes()
        val pseudoRandomKey = hmacSha256(ByteArray(32), exponent)
        val expected = hmacSha256(pseudoRandomKey, "hmac-sha256-key".encodeToByteArray() + byteArrayOf(1))

        assertContentEquals(expected, actual)
    }

    @Test
    fun randomValuesHaveRequiredFormats() {
        assertEquals(12, crypto.randomBytes(12).size)
        assertEquals(32, crypto.randomString(32).length)
        assertEquals(64, crypto.randomHex(32).length)
        assertTrue(crypto.newUuid().matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(data)

    private fun BigInteger.unsignedBytes(): ByteArray {
        val bytes = toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
