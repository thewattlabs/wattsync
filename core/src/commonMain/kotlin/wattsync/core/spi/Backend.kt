package wattsync.core.spi

import wattsync.core.hash.Hasher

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

interface BackendInputStream {
    suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int

    suspend fun close()
}

interface BackendOutputStream {
    suspend fun write(buffer: ByteArray, offset: Int, length: Int)

    suspend fun close()
}

interface Backend {
    suspend fun list(path: String): List<FileEntry>

    suspend fun metadata(path: String): FileMetadata

    suspend fun read(path: String): ByteArray

    suspend fun write(path: String, content: ByteArray)

    suspend fun delete(path: String, recursive: Boolean)

    suspend fun move(sourcePath: String, targetPath: String)

    suspend fun createDirectory(path: String)

    suspend fun openInputStream(path: String): BackendInputStream =
        BufferingBackendInputStream(read(path))

    suspend fun openOutputStream(path: String, sizeBytes: Long? = null): BackendOutputStream =
        BufferingBackendOutputStream { content -> write(path, content) }

    /**
     * Copies [sourcePath] to [targetPath] inside this backend.
     *
     * Backends that only tolerate one open transfer at a time (SFTP) override this, because the
     * default streams a read and a write through the same instance at the same time.
     */
    suspend fun duplicate(
        sourcePath: String,
        targetPath: String,
        hasher: Hasher,
        sizeBytes: Long? = null,
    ): StreamCopyResult = streamCopy(this, sourcePath, this, targetPath, hasher, sizeBytes)
}

class BufferingBackendInputStream(private val data: ByteArray) : BackendInputStream {
    private var position = 0

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position >= data.size) return -1
        val count = minOf(length, data.size - position)
        data.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override suspend fun close() = Unit
}

class BufferingBackendOutputStream(private val onClose: suspend (ByteArray) -> Unit) : BackendOutputStream {
    private var staging = ByteArray(0)
    private var size = 0

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        val needed = size + length
        if (needed > staging.size) {
            staging = staging.copyOf(maxOf(needed, staging.size * 2, 8192))
        }
        buffer.copyInto(staging, size, offset, offset + length)
        size = needed
    }

    override suspend fun close() {
        onClose(staging.copyOf(size))
    }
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
    val parked = parkedPath(targetPath)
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

fun parkedPath(path: String): String = stagedPath(path, PARKED_SUFFIX)

const val STAGING_SUFFIX = ".wattsync-staged"
const val PARKED_SUFFIX = ".wattsync-parked"
