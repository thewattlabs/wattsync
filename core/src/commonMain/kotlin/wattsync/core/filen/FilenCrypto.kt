package wattsync.core.filen

import kotlinx.serialization.Serializable

@Serializable
class FilenDerivedAuth(
    val encryptionKey: String,
    val derivedPassword: String,
)

interface FilenCrypto {
    fun deriveAuth(password: String, salt: String, authVersion: Int): FilenDerivedAuth

    fun encryptMetadata(
        plaintext: String,
        key: String,
        version: Int,
        nonce: ByteArray? = null,
    ): String

    fun decryptMetadata(encrypted: String, key: String): String

    fun encryptData(
        plaintext: ByteArray,
        key: String,
        version: Int,
        nonce: ByteArray? = null,
    ): ByteArray

    fun decryptData(ciphertext: ByteArray, key: String, version: Int): ByteArray

    fun hashName(name: String, authVersion: Int, hmacKey: ByteArray? = null): String

    fun deriveHmacKey(privateKeyBase64: String): ByteArray

    fun sha512Hex(data: ByteArray): String

    fun blake3Hex(data: ByteArray): String

    fun randomBytes(length: Int): ByteArray

    fun randomString(length: Int): String

    fun randomAlphanumeric(length: Int): String

    fun randomHex(length: Int): String

    fun newUuid(): String
}
