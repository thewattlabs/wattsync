package wattsync.core.vault

import wattsync.core.spi.BackendException

/**
 * An unlocked vault: the raw key every operation needs, and the crypto that consumes it.
 *
 * The key is held for exactly as long as the vault is, and [close] wipes it. Nothing outside this
 * class reads it, so a caller cannot keep a copy alive past the close — [rawKey] being a public
 * property would have made that guarantee impossible to keep.
 */
class Vault(
    private val rawKey: ByteArray,
    private val crypto: VaultCrypto,
    val shorteningThreshold: Int = DEFAULT_SHORTENING_THRESHOLD,
) {

    private var closed = false

    /** Wipes the key. Safe to call twice, and the vault refuses to work afterwards. */
    fun close() {
        if (closed) return
        closed = true
        rawKey.fill(0)
    }

    private fun key(): ByteArray {
        check(!closed) { "the vault is closed; it cannot encrypt or decrypt" }
        return rawKey
    }

    fun dirPath(dirId: String): String {
        val hash = crypto.hashDirectoryId(key(), dirId)
        return "$DATA_DIR/${hash.substring(0, 2)}/${hash.substring(2)}"
    }

    fun encryptName(dirId: String, cleartextName: String): String =
        crypto.encryptName(key(), dirId, cleartextName)

    fun decryptName(dirId: String, ciphertextName: String): String =
        crypto.decryptName(key(), dirId, ciphertextName)

    fun shortenName(ciphertextName: String): String = crypto.shortenName(ciphertextName)

    fun encryptContent(plaintext: ByteArray): ByteArray = crypto.encryptFileContent(key(), plaintext)

    fun decryptContent(ciphertext: ByteArray): ByteArray = crypto.decryptFileContent(key(), ciphertext)

    /**
     * One file, a chunk at a time. The key is the vault's, so a chunk handle cannot outlive a closed vault.
     */
    fun openFileEncryptor(): VaultFileEncryptor = crypto.openFileEncryptor(key())

    fun openFileDecryptor(header: ByteArray): VaultFileDecryptor = crypto.openFileDecryptor(key(), header)

    fun newDirId(): String {
        val bytes = crypto.randomBytes(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        return uuid(bytes)
    }

    fun plaintextSize(ciphertextLength: Long): Long {
        if (ciphertextLength < HEADER_LEN) {
            throw BackendException("file shorter than vault header: $ciphertextLength")
        }
        val contentLength = ciphertextLength - HEADER_LEN
        if (contentLength == 0L) return 0
        val chunks = (contentLength + CHUNK_CIPHERTEXT_LEN - 1) / CHUNK_CIPHERTEXT_LEN
        return contentLength - chunks * CHUNK_OVERHEAD
    }

    companion object {
        const val DATA_DIR = "d"
        const val FILE_SUFFIX = ".c9r"
        const val DEFLATED_SUFFIX = ".c9s"
        const val DIR_FILE_NAME = "dir.c9r"
        const val SYMLINK_FILE_NAME = "symlink.c9r"
        const val CONTENTS_FILE_NAME = "contents.c9r"
        const val INFLATED_FILE_NAME = "name.c9s"
        const val DIR_ID_BACKUP_FILE_NAME = "dirid.c9r"
        const val DEFAULT_SHORTENING_THRESHOLD = 220
        const val MASTERKEY_FILE_NAME = "masterkey.cryptomator"
        const val VAULT_CONFIG_FILE_NAME = "vault.cryptomator"

        private const val HEADER_LEN = 68L
        private const val CHUNK_CIPHERTEXT_LEN = 32 * 1024 + 28L
        private const val CHUNK_OVERHEAD = 28L

        val TYPE_FILES = setOf(
            DIR_FILE_NAME,
            SYMLINK_FILE_NAME,
            CONTENTS_FILE_NAME,
            INFLATED_FILE_NAME,
            DIR_ID_BACKUP_FILE_NAME,
        )

        fun uuid(bytes: ByteArray): String {
            require(bytes.size == 16) { "uuid requires 16 bytes" }
            val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                "${hex.substring(16, 20)}-${hex.substring(20)}"
        }
    }
}
