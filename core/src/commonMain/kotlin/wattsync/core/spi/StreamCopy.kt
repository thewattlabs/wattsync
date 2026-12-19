package wattsync.core.spi

import wattsync.core.hash.Hasher

const val DEFAULT_CHUNK_SIZE = 64 * 1024

data class StreamCopyResult(
    val sha256Hex: String,
    val bytesCopied: Long,
)

suspend fun hashFile(
    backend: Backend,
    path: String,
    hasher: Hasher,
    chunkSize: Int = DEFAULT_CHUNK_SIZE,
): StreamCopyResult {
    require(chunkSize > 0) { "chunkSize must be positive" }
    val input = backend.openInputStream(path)
    val digest = hasher.newIncrementalSha256()
    val buffer = ByteArray(chunkSize)
    var totalBytes = 0L
    try {
        while (true) {
            val read = input.read(buffer, 0, buffer.size)
            if (read < 0) break
            if (read == 0) continue
            digest.update(buffer, 0, read)
            totalBytes += read
        }
    } finally {
        input.close()
    }
    return StreamCopyResult(digest.hex(), totalBytes)
}

suspend fun streamCopy(
    source: Backend,
    sourcePath: String,
    target: Backend,
    targetPath: String,
    hasher: Hasher,
    sizeBytes: Long? = null,
    chunkSize: Int = DEFAULT_CHUNK_SIZE,
): StreamCopyResult {
    require(chunkSize > 0) { "chunkSize must be positive" }
    val input = source.openInputStream(sourcePath)
    val output = try {
        target.openOutputStream(targetPath, sizeBytes)
    } catch (failure: Throwable) {
        closeAfterFailure(input, failure)
        throw failure
    }
    val digest = hasher.newIncrementalSha256()
    val buffer = ByteArray(chunkSize)
    var totalBytes = 0L
    try {
        while (true) {
            val read = input.read(buffer, 0, buffer.size)
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            totalBytes += read
        }
    } finally {
        try {
            input.close()
        } finally {
            output.close()
        }
    }
    return StreamCopyResult(digest.hex(), totalBytes)
}

private suspend fun closeAfterFailure(stream: BackendInputStream, failure: Throwable) {
    try {
        stream.close()
    } catch (cleanupFailure: Throwable) {
        failure.addSuppressed(cleanupFailure)
    }
}

suspend fun Backend.writeStaged(
    path: String,
    content: ByteArray,
    stagingSuffix: String = STAGING_SUFFIX,
) {
    val staged = stagedPath(path, stagingSuffix)
    write(staged, content)
    try {
        moveParkingExisting(staged, path)
    } catch (e: Exception) {
        try {
            delete(staged, recursive = false)
        } catch (cleanupFailure: Exception) {
            e.addSuppressed(cleanupFailure)
        }
        throw e
    }
}

suspend fun copyStaged(
    source: Backend,
    sourcePath: String,
    target: Backend,
    targetPath: String,
    hasher: Hasher,
    sizeBytes: Long? = null,
    chunkSize: Int = DEFAULT_CHUNK_SIZE,
): StreamCopyResult {
    val staged = stagedPath(targetPath)
    val result = try {
        streamCopy(source, sourcePath, target, staged, hasher, sizeBytes, chunkSize)
    } catch (e: Exception) {
        try {
            target.delete(staged, recursive = false)
        } catch (cleanupFailure: Exception) {
            e.addSuppressed(cleanupFailure)
        }
        throw e
    }
    try {
        target.moveParkingExisting(staged, targetPath)
    } catch (e: Exception) {
        try {
            target.delete(staged, recursive = false)
        } catch (cleanupFailure: Exception) {
            e.addSuppressed(cleanupFailure)
        }
        throw e
    }
    return result
}
