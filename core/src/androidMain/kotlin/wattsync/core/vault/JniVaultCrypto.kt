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

    override fun openFileEncryptor(rawKey: ByteArray): VaultFileEncryptor {
        val handle = openHandle(VaultCryptoNative.vaultEncryptorNew(rawKey))
        return object : VaultFileEncryptor {
            private var closed = false

            override val header: ByteArray = call { VaultCryptoNative.vaultEncryptorHeader(handle) }

            override fun encryptChunk(plaintext: ByteArray): ByteArray {
                check(!closed) { "the encryptor is closed" }
                require(plaintext.size <= VaultCrypto.VAULT_FILE_CHUNK_BYTES) {
                    "a vault chunk carries at most ${VaultCrypto.VAULT_FILE_CHUNK_BYTES} bytes, got ${plaintext.size}"
                }
                return call { VaultCryptoNative.vaultEncryptorChunk(handle, plaintext) }
            }

            override fun close() {
                if (closed) return
                closed = true
                VaultCryptoNative.vaultEncryptorClose(handle)
            }
        }
    }

    override fun openFileDecryptor(rawKey: ByteArray, header: ByteArray): VaultFileDecryptor {
        val handle = openHandle(VaultCryptoNative.vaultDecryptorNew(rawKey, header))
        return object : VaultFileDecryptor {
            private var closed = false

            override fun decryptChunk(chunk: ByteArray): ByteArray {
                check(!closed) { "the decryptor is closed" }
                return call { VaultCryptoNative.vaultDecryptorChunk(handle, chunk) }
            }

            override fun close() {
                if (closed) return
                closed = true
                VaultCryptoNative.vaultDecryptorClose(handle)
            }
        }
    }

    /** A handle of `0` is the native side refusing the call, which for these two is a key or header it cannot use. */
    private fun openHandle(handle: Long): Long {
        if (handle == 0L) {
            throw BackendException("native vault crypto refused the file's key or header")
        }
        return handle
    }

    override fun randomBytes(length: Int): ByteArray =
        call { VaultCryptoNative.randomBytes(length) }
}
