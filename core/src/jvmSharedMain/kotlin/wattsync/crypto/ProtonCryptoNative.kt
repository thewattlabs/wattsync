package wattsync.crypto

object ProtonCryptoNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun derivePassphraseKey(
        passphrase: ByteArray,
        salt: ByteArray,
        iterations: Int,
        outputLen: Int,
    ): ByteArray?

    @JvmStatic external fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray?

    @JvmStatic external fun encryptContent(key: ByteArray, plaintext: ByteArray): ByteArray?

    @JvmStatic external fun decryptContent(key: ByteArray, ciphertext: ByteArray): ByteArray?

    @JvmStatic external fun generateSessionKey(): ByteArray?

    @JvmStatic external fun generateSalt(): ByteArray?

    @JvmStatic external fun sha256(data: ByteArray): ByteArray?

    @JvmStatic external fun base64Encode(data: ByteArray): ByteArray?

    @JvmStatic external fun base64Decode(data: ByteArray): ByteArray?

    @JvmStatic external fun srpComputeSession(
        modulusHex: ByteArray,
        generator: Int,
        username: ByteArray,
        password: ByteArray,
        salt: ByteArray,
        serverPublicKey: ByteArray,
    ): ByteArray?
}
