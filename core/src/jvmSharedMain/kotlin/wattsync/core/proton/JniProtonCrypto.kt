package wattsync.core.proton

import wattsync.core.spi.BackendException
import wattsync.crypto.ProtonCryptoNative

class JniProtonCrypto : ProtonCrypto {
    private fun call(block: () -> ByteArray?): ByteArray = try {
        block() ?: throw BackendException("native proton crypto call returned no data")
    } catch (e: IllegalStateException) {
        throw BackendException(e.message ?: "native proton crypto call failed", e)
    }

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
}
