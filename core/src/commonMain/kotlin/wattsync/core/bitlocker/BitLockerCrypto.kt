package wattsync.core.bitlocker

interface BitLockerCrypto {
    fun parseRecoveryKey(recoveryKey: String): ByteArray

    fun deriveFvek(recoveryKey: ByteArray, salt: ByteArray, iterations: Int): ByteArray

    fun derivePasswordKey(password: String, salt: ByteArray, iterations: Int): ByteArray

    fun decryptSector(fvek: ByteArray, sectorData: ByteArray, sectorNumber: Long): ByteArray

    fun encryptSector(fvek: ByteArray, sectorData: ByteArray, sectorNumber: Long): ByteArray

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray

    fun sha256(data: ByteArray): ByteArray

    fun generateSalt(): ByteArray
}
