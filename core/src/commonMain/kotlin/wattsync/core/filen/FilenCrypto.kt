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

    fun newDataHasher(): FilenDataHasher

    fun sha512Hex(data: ByteArray): String

    fun blake3Hex(data: ByteArray): String

    fun randomBytes(length: Int): ByteArray

    fun randomString(length: Int): String

    fun randomHex(length: Int): String

    fun newUuid(): String
}

/**
 * Hashes a file while it is uploaded, so the metadata digests match the ones the buffered writer
 * produced without holding the whole file in memory.
 */
interface FilenDataHasher {
    fun update(data: ByteArray)

    /** Returns the SHA-512 and BLAKE3 hex digests of everything written and closes the hasher. */
    fun finish(): Pair<String, String>
}
