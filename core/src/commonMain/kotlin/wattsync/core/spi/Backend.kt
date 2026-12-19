package wattsync.core.spi

data class FileEntry(
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
    val etag: String?,
)

data class FileMetadata(
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
    val etag: String?,
    val isDirectory: Boolean,
)

open class BackendException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface Backend {
    suspend fun list(path: String): List<FileEntry>

    suspend fun metadata(path: String): FileMetadata

    suspend fun read(path: String): ByteArray

    suspend fun write(path: String, content: ByteArray)

    suspend fun delete(path: String, recursive: Boolean)

    suspend fun move(sourcePath: String, targetPath: String)

    suspend fun createDirectory(path: String)
}

suspend fun Backend.exists(path: String): Boolean = try {
    metadata(path)
    true
} catch (e: BackendException) {
    false
}
