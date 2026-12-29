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

    /**
     * Starts a streamed encryption of one file, answering the state a chunk loop needs.
     *
     * The one-shot [encryptFileContent] stays, and stays the oracle: a streamed write must produce the same format, and
     * the same bytes for the same nonces, which `crypto-core`'s tests assert. This exists because the vault is the one
     * backend whose format is not the transport's: a pair on a vault cannot stream unless the format does.
     */
    fun openFileEncryptor(rawKey: ByteArray): VaultFileEncryptor

    /** Starts a streamed decryption from the file's first [VAULT_FILE_HEADER_BYTES] bytes. */
    fun openFileDecryptor(rawKey: ByteArray, header: ByteArray): VaultFileDecryptor

    fun randomBytes(length: Int): ByteArray

    companion object {
        /** The format's header: a nonce and the file's content key, sealed to the vault's encryption key. */
        const val VAULT_FILE_HEADER_BYTES: Int = 68

        /** The plaintext a chunk carries before its nonce and tag are added. */
        const val VAULT_FILE_CHUNK_BYTES: Int = 32 * 1024

        /** A chunk on the wire: nonce, ciphertext and tag. */
        const val VAULT_FILE_CHUNK_CIPHERTEXT_BYTES: Int = VAULT_FILE_CHUNK_BYTES + 12 + 16
    }
}

/**
 * One file being encrypted a chunk at a time.
 *
 * [header] is what the caller writes first, and it must be the same 68 bytes the chunk state was built from; [close] is
 * the only exit and is safe to call twice. A chunk may be shorter than [VaultCrypto.VAULT_FILE_CHUNK_BYTES] — that is
 * how a file ends — but never longer.
 */
interface VaultFileEncryptor {
    val header: ByteArray

    fun encryptChunk(plaintext: ByteArray): ByteArray

    fun close()
}

/**
 * One file being decrypted a chunk at a time.
 *
 * The format binds each chunk to its index and to the file's header, so chunks must be offered in order and unmodified;
 * anything else is a failure rather than a shorter file. A chunk that lost bytes fails its tag.
 */
interface VaultFileDecryptor {
    fun decryptChunk(chunk: ByteArray): ByteArray

    fun close()
}
