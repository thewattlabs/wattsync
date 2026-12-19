package wattsync.core.test

import wattsync.core.hash.Hasher
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.BackendInputStream
import wattsync.core.spi.BackendOutputStream
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.StreamCopyResult

/** Records how much traffic a transfer costs, so tests can assert on it instead of on wall time. */
class RecordingBackend(val inner: FakeBackend = FakeBackend()) : Backend by inner {

    var bytesRead = 0L
    var bytesWritten = 0L
    var readsOpened = 0
    var writesOpened = 0
    var wholeFileWrites = 0
    var duplicates = 0

    override suspend fun openInputStream(path: String): BackendInputStream {
        readsOpened++
        val stream = inner.openInputStream(path)
        return object : BackendInputStream {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val read = stream.read(buffer, offset, length)
                if (read > 0) bytesRead += read
                return read
            }

            override suspend fun close() = stream.close()
        }
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        writesOpened++
        val stream = inner.openOutputStream(path, sizeBytes)
        return object : BackendOutputStream {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                bytesWritten += length
                stream.write(buffer, offset, length)
            }

            override suspend fun close() = stream.close()
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        wholeFileWrites++
        bytesWritten += content.size
        inner.write(path, content)
    }

    override suspend fun duplicate(
        sourcePath: String,
        targetPath: String,
        hasher: Hasher,
        sizeBytes: Long?,
    ): StreamCopyResult {
        duplicates++
        val content = inner.read(sourcePath)
        inner.write(targetPath, content)
        return StreamCopyResult(hasher.sha256Hex(content), content.size.toLong())
    }

    fun clearCounters() {
        bytesRead = 0
        bytesWritten = 0
        readsOpened = 0
        writesOpened = 0
        wholeFileWrites = 0
        duplicates = 0
    }
}

/**
 * Behaves like an SFTP channel: one transfer at a time, and a copy inside the backend has to go
 * through [duplicate] instead of interleaving a read and a write.
 */
class SingleTransferBackend : Backend {

    val files = mutableMapOf<String, ByteArray>()
    var duplicateCalls = 0
    private var busy = false

    override suspend fun list(path: String): List<FileEntry> = files.map { (filePath, bytes) ->
        FileEntry(filePath, false, bytes.size.toLong(), 1L, null)
    }

    override suspend fun metadata(path: String): FileMetadata =
        files[path]?.let { FileMetadata(it.size.toLong(), 1L, null, isDirectory = false) }
            ?: throw NotFoundException("not found: $path")

    override suspend fun read(path: String): ByteArray =
        files[path]?.copyOf() ?: throw NotFoundException("not found: $path")

    override suspend fun write(path: String, content: ByteArray) {
        files[path] = content.copyOf()
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        files.remove(path)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        files[targetPath] = files.remove(sourcePath) ?: throw NotFoundException("not found: $sourcePath")
    }

    override suspend fun createDirectory(path: String) = Unit

    override suspend fun openInputStream(path: String): BackendInputStream {
        val data = files[path]?.copyOf() ?: throw NotFoundException("not found: $path")
        enter()
        var position = 0
        return object : BackendInputStream {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= data.size) return -1
                val count = minOf(length, data.size - position)
                data.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }

            override suspend fun close() {
                busy = false
            }
        }
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        enter()
        val collected = mutableListOf<Byte>()
        return object : BackendOutputStream {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                for (index in offset until offset + length) collected.add(buffer[index])
            }

            override suspend fun close() {
                files[path] = collected.toByteArray()
                busy = false
            }
        }
    }

    override suspend fun duplicate(
        sourcePath: String,
        targetPath: String,
        hasher: Hasher,
        sizeBytes: Long?,
    ): StreamCopyResult {
        duplicateCalls++
        val content = read(sourcePath)
        write(targetPath, content)
        return StreamCopyResult(hasher.sha256Hex(content), content.size.toLong())
    }

    private fun enter() {
        if (busy) {
            throw BackendException(
                "this backend allows one transfer at a time; use duplicate() for a copy inside it",
            )
        }
        busy = true
    }
}
