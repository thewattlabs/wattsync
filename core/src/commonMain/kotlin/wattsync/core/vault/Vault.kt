package wattsync.core.vault

import wattsync.core.spi.BackendException

class Vault(
    val rawKey: ByteArray,
    private val crypto: VaultCrypto,
    val shorteningThreshold: Int = DEFAULT_SHORTENING_THRESHOLD,
) {

    fun dirPath(dirId: String): String {
        val hash = crypto.hashDirectoryId(rawKey, dirId)
        return "$DATA_DIR/${hash.substring(0, 2)}/${hash.substring(2)}"
    }

    fun encryptName(dirId: String, cleartextName: String): String =
        crypto.encryptName(rawKey, dirId, cleartextName)

    fun decryptName(dirId: String, ciphertextName: String): String =
        crypto.decryptName(rawKey, dirId, ciphertextName)

    fun shortenName(ciphertextName: String): String = crypto.shortenName(ciphertextName)

    fun encryptContent(plaintext: ByteArray): ByteArray = crypto.encryptFileContent(rawKey, plaintext)

    fun decryptContent(ciphertext: ByteArray): ByteArray = crypto.decryptFileContent(rawKey, ciphertext)

    fun newContentHeader(): ByteArray = crypto.newFileContentHeader(rawKey)

    fun encryptContentChunk(header: ByteArray, index: Long, plaintext: ByteArray): ByteArray =
        crypto.encryptFileContentChunk(rawKey, header, index, plaintext)

    fun decryptContentChunk(header: ByteArray, index: Long, chunk: ByteArray): ByteArray =
        crypto.decryptFileContentChunk(rawKey, header, index, chunk)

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

        const val HEADER_LEN = 68L
        const val CHUNK_CLEARTEXT_LEN = 32L * 1024
        const val CHUNK_CIPHERTEXT_LEN = CHUNK_CLEARTEXT_LEN + 28L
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
