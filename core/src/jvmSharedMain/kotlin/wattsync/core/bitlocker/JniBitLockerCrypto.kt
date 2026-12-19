package wattsync.core.bitlocker

import wattsync.core.spi.BackendException
import wattsync.crypto.BitLockerCryptoNative

class JniBitLockerCrypto : BitLockerCrypto {
    private fun call(block: () -> ByteArray?): ByteArray = try {
        block() ?: throw BackendException("native bitlocker crypto call returned no data")
    } catch (e: IllegalStateException) {
        throw BackendException(e.message ?: "native bitlocker crypto call failed", e)
    }

    override fun parseRecoveryKey(recoveryKey: String): ByteArray = call {
        BitLockerCryptoNative.parseRecoveryKey(recoveryKey.encodeToByteArray())
    }

    override fun deriveFvek(recoveryKey: ByteArray, salt: ByteArray, iterations: Int): ByteArray = call {
        BitLockerCryptoNative.deriveFvek(recoveryKey, salt, iterations)
    }

    override fun derivePasswordKey(password: String, salt: ByteArray, iterations: Int): ByteArray = call {
        BitLockerCryptoNative.derivePasswordKey(password.encodeToByteArray(), salt, iterations)
    }

    override fun decryptSector(fvek: ByteArray, sectorData: ByteArray, sectorNumber: Long): ByteArray = call {
        BitLockerCryptoNative.decryptSector(fvek, sectorData, sectorNumber)
    }

    override fun encryptSector(fvek: ByteArray, sectorData: ByteArray, sectorNumber: Long): ByteArray = call {
        BitLockerCryptoNative.encryptSector(fvek, sectorData, sectorNumber)
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = call {
        BitLockerCryptoNative.hmacSha256(key, data)
    }

    override fun sha256(data: ByteArray): ByteArray = call {
        BitLockerCryptoNative.sha256(data)
    }

    override fun generateSalt(): ByteArray = call {
        BitLockerCryptoNative.generateSalt()
    }
}
