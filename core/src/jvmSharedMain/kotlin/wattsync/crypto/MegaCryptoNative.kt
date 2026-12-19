package wattsync.crypto

object MegaCryptoNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun deriveMasterKey(email: ByteArray, password: ByteArray): ByteArray?

    @JvmStatic external fun deriveLoginHash(masterKey: ByteArray, email: ByteArray): ByteArray?

    @JvmStatic external fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray?

    @JvmStatic external fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray?

    @JvmStatic external fun aesCtrEncrypt(key: ByteArray, data: ByteArray): ByteArray?

    @JvmStatic external fun aesCtrDecrypt(key: ByteArray, data: ByteArray): ByteArray?

    @JvmStatic external fun encryptAttributes(key: ByteArray, plaintext: ByteArray): ByteArray?

    @JvmStatic external fun decryptAttributes(key: ByteArray, ciphertext: ByteArray): ByteArray?

    @JvmStatic external fun unwrapNodeKey(encryptedKey: ByteArray, masterKey: ByteArray): ByteArray?

    @JvmStatic external fun generateNodeKey(): ByteArray?

    @JvmStatic external fun generateRandomKey(): ByteArray?

    @JvmStatic external fun base64EncodeUrlsafe(data: ByteArray): ByteArray?

    @JvmStatic external fun base64DecodeUrlsafe(data: ByteArray): ByteArray?

    @JvmStatic external fun sha256(data: ByteArray): ByteArray?
}
