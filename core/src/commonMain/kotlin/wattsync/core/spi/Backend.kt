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

class NotFoundException(message: String, cause: Throwable? = null) : BackendException(message, cause)

class ValidationException(message: String) : BackendException(message)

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
} catch (e: NotFoundException) {
    false
}

suspend fun Backend.metadataOrNull(path: String): FileMetadata? = try {
    metadata(path)
} catch (e: NotFoundException) {
    null
}

suspend fun Backend.writeReplacing(path: String, content: ByteArray, stagingSuffix: String = STAGING_SUFFIX) {
    val staged = stagedPath(path, stagingSuffix)
    write(staged, content)
    try {
        move(staged, path)
    } catch (e: Exception) {
        try {
            delete(staged, recursive = false)
        } catch (cleanupFailure: Exception) {
            e.addSuppressed(cleanupFailure)
        }
        throw e
    }
}

suspend fun Backend.moveParkingExisting(sourcePath: String, targetPath: String) {
    if (sourcePath == targetPath) return
    val parked = stagedPath(targetPath, PARKED_SUFFIX)
    val hadTarget = metadataOrNull(targetPath) != null
    if (hadTarget) {
        move(targetPath, parked)
    }
    try {
        move(sourcePath, targetPath)
    } catch (e: Exception) {
        if (hadTarget) {
            try {
                move(parked, targetPath)
            } catch (restoreFailure: Exception) {
                e.addSuppressed(restoreFailure)
            }
        }
        throw e
    }
    if (hadTarget) {
        try {
            delete(parked, recursive = true)
        } catch (_: Exception) {
        }
    }
}

fun stagedPath(path: String, stagingSuffix: String = STAGING_SUFFIX): String {
    val normalized = wattsync.core.paths.Paths.normalize(path)
    val parent = wattsync.core.paths.Paths.parent(normalized)
    val name = wattsync.core.paths.Paths.name(normalized)
    val stagedName = "$name$stagingSuffix"
    return if (parent.isEmpty()) stagedName else "$parent/$stagedName"
}

const val STAGING_SUFFIX = ".wattsync-staged"
const val PARKED_SUFFIX = ".wattsync-parked"
