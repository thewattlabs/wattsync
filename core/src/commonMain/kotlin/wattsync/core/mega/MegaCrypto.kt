package wattsync.core.mega

interface MegaCrypto {
    fun deriveMasterKey(email: String, password: String): ByteArray

    fun deriveLoginHash(masterKey: ByteArray, email: String): String

    fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray

    fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray

    fun aesCtrEncrypt(key: ByteArray, data: ByteArray): ByteArray

    fun aesCtrDecrypt(key: ByteArray, data: ByteArray): ByteArray

    fun encryptAttributes(key: ByteArray, plaintext: ByteArray): ByteArray

    fun decryptAttributes(key: ByteArray, ciphertext: ByteArray): ByteArray

    fun unwrapNodeKey(encryptedKey: ByteArray, masterKey: ByteArray): ByteArray

    fun generateNodeKey(): ByteArray

    fun generateRandomKey(): ByteArray

    fun base64EncodeUrlsafe(data: ByteArray): String

    fun base64DecodeUrlsafe(data: String): ByteArray

    fun sha256(data: ByteArray): ByteArray
}
