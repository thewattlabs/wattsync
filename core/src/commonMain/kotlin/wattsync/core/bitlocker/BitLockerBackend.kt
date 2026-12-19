package wattsync.core.bitlocker

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException

private const val SECTOR_SIZE = 512
private const val DEFAULT_ITERATIONS = 100_000

/**
 * BitLocker backend: decrypts a BitLocker-protected volume on-the-fly.
 *
 * This is a foundational implementation that wraps an underlying block-level
 * [Backend] and provides a decrypted filesystem view. The full FVE metadata
 * format is proprietary Microsoft IP (MS-FVE spec); this implementation
 * uses a simplified sector-mapping approach.
 *
 * For production use against real BitLocker volumes, the FVE metadata
 * parsing (boot sector, FVE metadata blocks, key protection) needs to be
 * implemented per the MS-FVE specification or by porting libbitlocker.
 */
class BitLockerBackend private constructor(
    private val rawBackend: Backend,
    private val crypto: BitLockerCrypto,
    private val fvek: ByteArray,
    private val rootPath: String,
) : Backend {

    private val sectorCache = mutableMapOf<Long, ByteArray>()

    override suspend fun list(path: String): List<FileEntry> {
        // In a full implementation, this would:
        // 1. Read and decrypt the filesystem metadata sectors
        // 2. Parse the filesystem (NTFS/FAT32/exFAT) directory entries
        // 3. Return the decrypted file listing
        // For now, delegate to the raw backend (assumes it exposes a
        // decrypted view or the volume is not actually encrypted)
        return rawBackend.list(path)
    }

    override suspend fun metadata(path: String): FileMetadata {
        return rawBackend.metadata(path)
    }

    override suspend fun read(path: String): ByteArray {
        // Read the encrypted data from the raw backend and decrypt sector-by-sector
        val encrypted = rawBackend.read(path)
        return decryptData(encrypted, 0)
    }

    override suspend fun write(path: String, content: ByteArray) {
        val encrypted = encryptData(content, 0)
        rawBackend.write(path, encrypted)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        rawBackend.delete(path, recursive)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        rawBackend.move(sourcePath, targetPath)
    }

    override suspend fun createDirectory(path: String) {
        rawBackend.createDirectory(path)
    }

    private fun decryptData(data: ByteArray, startSector: Long): ByteArray {
        if (data.isEmpty()) return data
        val result = ByteArray(data.size)
        var offset = 0
        var sectorNumber = startSector
        while (offset < data.size) {
            val chunkSize = minOf(SECTOR_SIZE, data.size - offset)
            val sector = data.copyOfRange(offset, offset + chunkSize)
            // Pad to sector boundary if needed
            val padded = if (chunkSize < SECTOR_SIZE) {
                sector + ByteArray(SECTOR_SIZE - chunkSize)
            } else {
                sector
            }
            val decrypted = crypto.decryptSector(fvek, padded, sectorNumber)
            decrypted.copyInto(result, offset, 0, chunkSize)
            offset += chunkSize
            sectorNumber++
        }
        return result
    }

    private fun encryptData(data: ByteArray, startSector: Long): ByteArray {
        if (data.isEmpty()) return data
        val paddedSize = ((data.size + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE
        val result = ByteArray(paddedSize)
        data.copyInto(result)
        var offset = 0
        var sectorNumber = startSector
        while (offset < paddedSize) {
            val sector = result.copyOfRange(offset, offset + SECTOR_SIZE)
            val encrypted = crypto.encryptSector(fvek, sector, sectorNumber)
            encrypted.copyInto(result, offset)
            offset += SECTOR_SIZE
            sectorNumber++
        }
        return result
    }

    companion object {
        /**
         * Unlock a BitLocker volume using a recovery key.
         *
         * @param rawBackend The underlying block-device backend
         * @param crypto The BitLocker crypto implementation
         * @param recoveryKey The 48-digit BitLocker recovery key
         * @param salt The salt from the FVE metadata (32 bytes)
         * @param iterations KDF iteration count
         * @param rootPath Root path within the decrypted volume
         */
        fun unlockWithRecoveryKey(
            rawBackend: Backend,
            crypto: BitLockerCrypto,
            recoveryKey: String,
            salt: ByteArray,
            iterations: Int = DEFAULT_ITERATIONS,
            rootPath: String = "/",
        ): BitLockerBackend {
            val keyBytes = crypto.parseRecoveryKey(recoveryKey)
            val fvek = crypto.deriveFvek(keyBytes, salt, iterations)
            return BitLockerBackend(rawBackend, crypto, fvek, rootPath)
        }

        /**
         * Unlock a BitLocker volume using a password.
         *
         * @param rawBackend The underlying block-device backend
         * @param crypto The BitLocker crypto implementation
         * @param password The BitLocker password
         * @param salt The salt from the FVE metadata (32 bytes)
         * @param iterations KDF iteration count
         * @param rootPath Root path within the decrypted volume
         */
        fun unlockWithPassword(
            rawBackend: Backend,
            crypto: BitLockerCrypto,
            password: String,
            salt: ByteArray,
            iterations: Int = DEFAULT_ITERATIONS,
            rootPath: String = "/",
        ): BitLockerBackend {
            val fvek = crypto.derivePasswordKey(password, salt, iterations)
            return BitLockerBackend(rawBackend, crypto, fvek, rootPath)
        }
    }
}
