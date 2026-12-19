package wattsync.crypto

object BitLockerCryptoNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun parseRecoveryKey(recoveryKey: ByteArray): ByteArray?

    @JvmStatic external fun deriveFvek(recoveryKey: ByteArray, salt: ByteArray, iterations: Int): ByteArray?

    @JvmStatic external fun derivePasswordKey(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray?

    @JvmStatic external fun decryptSector(fvek: ByteArray, sectorData: ByteArray, sectorNumber: Long): ByteArray?

    @JvmStatic external fun encryptSector(fvek: ByteArray, sectorData: ByteArray, sectorNumber: Long): ByteArray?

    @JvmStatic external fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray?

    @JvmStatic external fun sha256(data: ByteArray): ByteArray?

    @JvmStatic external fun generateSalt(): ByteArray?
}
