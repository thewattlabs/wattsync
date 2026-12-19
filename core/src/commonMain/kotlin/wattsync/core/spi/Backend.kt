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
    val sha256: String?,
)

interface Backend {
    suspend fun list(path: String): List<FileEntry>

    suspend fun metadata(path: String): FileMetadata

    suspend fun read(path: String, offset: Long, length: Int): ByteArray

    suspend fun write(path: String, content: ByteArray, overwrite: Boolean)

    suspend fun delete(path: String, recursive: Boolean)

    suspend fun move(sourcePath: String, targetPath: String)

    suspend fun createDirectory(path: String)
}
