package wattsync.crypto

object FilenCryptoNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun deriveAuth(
        password: ByteArray,
        salt: ByteArray,
        authVersion: Int,
    ): ByteArray?

    @JvmStatic external fun encryptMetadata(
        plaintext: ByteArray,
        key: ByteArray,
        version: Int,
        nonce: ByteArray,
    ): ByteArray?

    @JvmStatic external fun decryptMetadata(encrypted: ByteArray, key: ByteArray): ByteArray?

    @JvmStatic external fun encryptData(
        plaintext: ByteArray,
        key: ByteArray,
        version: Int,
        nonce: ByteArray,
    ): ByteArray?

    @JvmStatic external fun decryptData(
        ciphertext: ByteArray,
        key: ByteArray,
        version: Int,
    ): ByteArray?

    @JvmStatic external fun hashName(
        name: ByteArray,
        authVersion: Int,
        hmacKey: ByteArray,
    ): ByteArray?

    @JvmStatic external fun deriveHmacKey(privateKey: ByteArray): ByteArray?

    @JvmStatic external fun sha512Hex(data: ByteArray): ByteArray?

    @JvmStatic external fun blake3Hex(data: ByteArray): ByteArray?

    @JvmStatic external fun randomBytes(length: Int): ByteArray?

    @JvmStatic external fun randomString(length: Int): ByteArray?

    @JvmStatic external fun randomHex(length: Int): ByteArray?

    @JvmStatic external fun newUuid(): ByteArray?

    @JvmStatic external fun newDataHasher(): Long

    @JvmStatic external fun dataHasherUpdate(handle: Long, data: ByteArray): Boolean

    @JvmStatic external fun dataHasherFinish(handle: Long): ByteArray?
}
