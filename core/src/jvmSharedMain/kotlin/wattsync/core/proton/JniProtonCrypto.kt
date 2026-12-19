package wattsync.core.proton

import wattsync.core.spi.BackendException
import wattsync.crypto.ProtonCryptoNative
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class JniProtonCrypto : ProtonCrypto {
    private val json = Json { ignoreUnknownKeys = true }

    private fun call(block: () -> ByteArray?): ByteArray = try {
        block() ?: throw BackendException("native proton crypto call returned no data")
    } catch (e: IllegalStateException) {
        throw BackendException(e.message ?: "native proton crypto call failed", e)
    }

    private fun hexDecode(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    override fun derivePassphraseKey(
        passphrase: ByteArray,
        salt: ByteArray,
        iterations: Int,
        outputLen: Int,
    ): ByteArray = call {
        ProtonCryptoNative.derivePassphraseKey(passphrase, salt, iterations, outputLen)
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = call {
        ProtonCryptoNative.hmacSha256(key, data)
    }

    override fun encryptContent(key: ByteArray, plaintext: ByteArray): ByteArray = call {
        ProtonCryptoNative.encryptContent(key, plaintext)
    }

    override fun decryptContent(key: ByteArray, ciphertext: ByteArray): ByteArray = call {
        ProtonCryptoNative.decryptContent(key, ciphertext)
    }

    override fun generateSessionKey(): ByteArray = call {
        ProtonCryptoNative.generateSessionKey()
    }

    override fun generateSalt(): ByteArray = call {
        ProtonCryptoNative.generateSalt()
    }

    override fun sha256(data: ByteArray): ByteArray = call {
        ProtonCryptoNative.sha256(data)
    }

    override fun base64Encode(data: ByteArray): String =
        call { ProtonCryptoNative.base64Encode(data) }.decodeToString()

    override fun base64Decode(data: String): ByteArray = call {
        ProtonCryptoNative.base64Decode(data.encodeToByteArray())
    }

    override fun srpComputeSession(
        modulusHex: String,
        generator: Int,
        username: String,
        password: String,
        salt: ByteArray,
        serverPublicKey: ByteArray,
    ): SrpSessionResult {
        val resultJson = call {
            ProtonCryptoNative.srpComputeSession(
                modulusHex.encodeToByteArray(),
                generator,
                username.encodeToByteArray(),
                password.encodeToByteArray(),
                salt,
                serverPublicKey,
            )
        }.decodeToString()
        val obj = json.parseToJsonElement(resultJson).jsonObject
        return SrpSessionResult(
            sessionKey = hexDecode(obj["sessionKey"]!!.jsonPrimitive.content),
            clientProof = hexDecode(obj["clientProof"]!!.jsonPrimitive.content),
            clientPublicKey = hexDecode(obj["clientPublicKey"]!!.jsonPrimitive.content),
        )
    }
}
