package wattsync.core.vault

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import wattsync.core.spi.BackendException
import wattsync.crypto.VaultCryptoNative

class JniVaultCrypto : VaultCrypto {
    private val json = Json { ignoreUnknownKeys = true }

    private fun call(block: () -> ByteArray?): ByteArray = try {
        block() ?: throw BackendException("native vault crypto call returned no data")
    } catch (e: IllegalStateException) {
        throw BackendException(e.message ?: "native vault crypto call failed", e)
    }

    override fun createVault(passphrase: String): CreateVaultResult =
        json.decodeFromString(call { VaultCryptoNative.createVault(passphrase.encodeToByteArray()) }.decodeToString())

    override fun unlockVault(
        masterkeyFile: String,
        vaultConfigFile: String,
        passphrase: String,
    ): UnlockVaultResult = json.decodeFromString(
        call {
            VaultCryptoNative.unlockVault(
                masterkeyFile.encodeToByteArray(),
                vaultConfigFile.encodeToByteArray(),
                passphrase.encodeToByteArray(),
            )
        }.decodeToString(),
    )

    override fun hashDirectoryId(rawKey: ByteArray, dirId: String): String =
        call { VaultCryptoNative.hashDirectoryId(rawKey, dirId.encodeToByteArray()) }.decodeToString()

    override fun encryptName(rawKey: ByteArray, dirId: String, cleartextName: String): String =
        call {
            VaultCryptoNative.encryptName(rawKey, dirId.encodeToByteArray(), cleartextName.encodeToByteArray())
        }.decodeToString()

    override fun decryptName(rawKey: ByteArray, dirId: String, ciphertextName: String): String =
        call {
            VaultCryptoNative.decryptName(rawKey, dirId.encodeToByteArray(), ciphertextName.encodeToByteArray())
        }.decodeToString()

    override fun shortenName(ciphertextName: String): String =
        call { VaultCryptoNative.shortenName(ciphertextName.encodeToByteArray()) }.decodeToString()

    override fun encryptFileContent(rawKey: ByteArray, plaintext: ByteArray): ByteArray =
        call { VaultCryptoNative.encryptFileContent(rawKey, plaintext) }

    override fun decryptFileContent(rawKey: ByteArray, ciphertext: ByteArray): ByteArray =
        call { VaultCryptoNative.decryptFileContent(rawKey, ciphertext) }

    override fun newFileContentHeader(rawKey: ByteArray): ByteArray =
        call { VaultCryptoNative.newFileContentHeader(rawKey) }

    override fun encryptFileContentChunk(
        rawKey: ByteArray,
        header: ByteArray,
        index: Long,
        plaintext: ByteArray,
    ): ByteArray = call { VaultCryptoNative.encryptFileContentChunk(rawKey, header, index, plaintext) }

    override fun decryptFileContentChunk(
        rawKey: ByteArray,
        header: ByteArray,
        index: Long,
        chunk: ByteArray,
    ): ByteArray = call { VaultCryptoNative.decryptFileContentChunk(rawKey, header, index, chunk) }

    override fun randomBytes(length: Int): ByteArray =
        call { VaultCryptoNative.randomBytes(length) }
}
