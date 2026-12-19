package wattsync.crypto

object VaultCryptoNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun createVault(passphrase: ByteArray): ByteArray?

    @JvmStatic external fun unlockVault(
        masterkeyFile: ByteArray,
        vaultConfigFile: ByteArray,
        passphrase: ByteArray,
    ): ByteArray?

    @JvmStatic external fun hashDirectoryId(rawKey: ByteArray, dirId: ByteArray): ByteArray?

    @JvmStatic external fun encryptName(
        rawKey: ByteArray,
        dirId: ByteArray,
        cleartextName: ByteArray,
    ): ByteArray?

    @JvmStatic external fun decryptName(
        rawKey: ByteArray,
        dirId: ByteArray,
        ciphertextName: ByteArray,
    ): ByteArray?

    @JvmStatic external fun shortenName(ciphertextName: ByteArray): ByteArray?

    @JvmStatic external fun encryptFileContent(rawKey: ByteArray, plaintext: ByteArray): ByteArray?

    @JvmStatic external fun decryptFileContent(rawKey: ByteArray, ciphertext: ByteArray): ByteArray?

    @JvmStatic external fun newFileContentHeader(rawKey: ByteArray): ByteArray?

    @JvmStatic external fun encryptFileContentChunk(
        rawKey: ByteArray,
        header: ByteArray,
        index: Long,
        plaintext: ByteArray,
    ): ByteArray?

    @JvmStatic external fun decryptFileContentChunk(
        rawKey: ByteArray,
        header: ByteArray,
        index: Long,
        chunk: ByteArray,
    ): ByteArray?

    @JvmStatic external fun randomBytes(length: Int): ByteArray?
}
