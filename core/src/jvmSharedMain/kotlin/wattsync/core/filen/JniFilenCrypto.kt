package wattsync.core.filen

import kotlinx.serialization.json.Json
import wattsync.core.spi.BackendException
import wattsync.crypto.FilenCryptoNative

class JniFilenCrypto : FilenCrypto {
    private fun call(block: () -> ByteArray?): ByteArray = try {
        block() ?: throw BackendException("native filen crypto call returned no data")
    } catch (e: IllegalStateException) {
        throw BackendException(e.message ?: "native filen crypto call failed", e)
    }

    override fun deriveAuth(password: String, salt: String, authVersion: Int): FilenDerivedAuth =
        Json.decodeFromString(
            call {
                FilenCryptoNative.deriveAuth(
                    password.encodeToByteArray(),
                    salt.encodeToByteArray(),
                    authVersion,
                )
            }.decodeToString(),
        )

    override fun encryptMetadata(
        plaintext: String,
        key: String,
        version: Int,
        nonce: ByteArray?,
    ): String = call {
        FilenCryptoNative.encryptMetadata(
            plaintext.encodeToByteArray(),
            key.encodeToByteArray(),
            version,
            nonce ?: ByteArray(0),
        )
    }.decodeToString()

    override fun decryptMetadata(encrypted: String, key: String): String = call {
        FilenCryptoNative.decryptMetadata(encrypted.encodeToByteArray(), key.encodeToByteArray())
    }.decodeToString()

    override fun encryptData(
        plaintext: ByteArray,
        key: String,
        version: Int,
        nonce: ByteArray?,
    ): ByteArray = call {
        FilenCryptoNative.encryptData(
            plaintext,
            key.encodeToByteArray(),
            version,
            nonce ?: ByteArray(0),
        )
    }

    override fun decryptData(ciphertext: ByteArray, key: String, version: Int): ByteArray = call {
        FilenCryptoNative.decryptData(ciphertext, key.encodeToByteArray(), version)
    }

    override fun hashName(name: String, authVersion: Int, hmacKey: ByteArray?): String = call {
        FilenCryptoNative.hashName(
            name.encodeToByteArray(),
            authVersion,
            hmacKey ?: ByteArray(0),
        )
    }.decodeToString()

    override fun deriveHmacKey(privateKeyBase64: String): ByteArray = call {
        FilenCryptoNative.deriveHmacKey(privateKeyBase64.encodeToByteArray())
    }

    override fun sha512Hex(data: ByteArray): String =
        call { FilenCryptoNative.sha512Hex(data) }.decodeToString()

    override fun blake3Hex(data: ByteArray): String =
        call { FilenCryptoNative.blake3Hex(data) }.decodeToString()

    override fun randomBytes(length: Int): ByteArray = call {
        FilenCryptoNative.randomBytes(length)
    }

    override fun randomString(length: Int): String =
        call { FilenCryptoNative.randomString(length) }.decodeToString()

    override fun randomAlphanumeric(length: Int): String =
        call { FilenCryptoNative.randomAlphanumeric(length) }.decodeToString()

    override fun randomHex(length: Int): String =
        call { FilenCryptoNative.randomHex(length) }.decodeToString()

    override fun newUuid(): String = call { FilenCryptoNative.newUuid() }.decodeToString()
}
