package wattsync.core.test

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata

class FakeBackend : Backend {
    val files = mutableMapOf<String, ByteArray>()
    val directories = mutableSetOf<String>()
    val mtimes = mutableMapOf<String, Long>()
    var failReadsFor: String? = null
    var failWritesFor: String? = null

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val prefix = if (normalized.isEmpty()) "" else "$normalized/"
        val entries = mutableListOf<FileEntry>()
        for (dir in directories) {
            if (dir == normalized) continue
            if (normalized.isEmpty() || dir.startsWith(prefix)) {
                entries.add(FileEntry(dir, true, null, null, null))
            }
        }
        for ((p, bytes) in files) {
            if (normalized.isEmpty() || p.startsWith(prefix)) {
                entries.add(FileEntry(p, false, bytes.size.toLong(), mtimes[p], null))
            }
        }
        return entries
    }

    override suspend fun metadata(path: String): FileMetadata {
        val bytes = files[path]
        if (bytes != null) {
            return FileMetadata(bytes.size.toLong(), mtimes[path], null, isDirectory = false)
        }
        if (directories.contains(path)) {
            return FileMetadata(0, null, null, isDirectory = true)
        }
        throw BackendException("not found: $path")
    }

    override suspend fun read(path: String): ByteArray {
        if (path == failReadsFor) throw BackendException("injected read failure")
        return files[path]?.copyOf() ?: throw BackendException("not found: $path")
    }

    override suspend fun write(path: String, content: ByteArray) {
        if (path == failWritesFor) throw BackendException("injected write failure")
        files[path] = content.copyOf()
        val parent = Paths.parent(path)
        if (parent.isNotEmpty()) directories.add(parent)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        if (files.remove(path) == null && !directories.remove(path)) {
            throw BackendException("not found: $path")
        }
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val bytes = files.remove(sourcePath) ?: throw BackendException("not found: $sourcePath")
        files[targetPath] = bytes
        val parent = Paths.parent(targetPath)
        if (parent.isNotEmpty()) directories.add(parent)
    }

    override suspend fun createDirectory(path: String) {
        directories.add(Paths.normalize(path))
    }
}
