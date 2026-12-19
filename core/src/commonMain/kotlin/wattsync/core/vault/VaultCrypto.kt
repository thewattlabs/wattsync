package wattsync.core.vault

import kotlinx.serialization.Serializable

@Serializable
data class CreateVaultResult(
    val masterkeyFile: String,
    val vaultConfigFile: String,
    val rawKey: String,
)

@Serializable
data class UnlockVaultResult(
    val rawKey: String,
    val format: Int,
    val cipherCombo: String,
    val shorteningThreshold: Int,
    val vaultId: String,
)

interface VaultCrypto {
    fun createVault(passphrase: String): CreateVaultResult

    fun unlockVault(masterkeyFile: String, vaultConfigFile: String, passphrase: String): UnlockVaultResult

    fun hashDirectoryId(rawKey: ByteArray, dirId: String): String

    fun encryptName(rawKey: ByteArray, dirId: String, cleartextName: String): String

    fun decryptName(rawKey: ByteArray, dirId: String, ciphertextName: String): String

    fun shortenName(ciphertextName: String): String

    fun encryptFileContent(rawKey: ByteArray, plaintext: ByteArray): ByteArray

    fun decryptFileContent(rawKey: ByteArray, ciphertext: ByteArray): ByteArray

    fun newFileContentHeader(rawKey: ByteArray): ByteArray

    fun encryptFileContentChunk(
        rawKey: ByteArray,
        header: ByteArray,
        index: Long,
        plaintext: ByteArray,
    ): ByteArray

    fun decryptFileContentChunk(
        rawKey: ByteArray,
        header: ByteArray,
        index: Long,
        chunk: ByteArray,
    ): ByteArray

    fun randomBytes(length: Int): ByteArray
}
