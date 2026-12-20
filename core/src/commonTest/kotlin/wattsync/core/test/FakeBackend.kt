package wattsync.core.test

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException

class FakeBackend : Backend {
    val files = mutableMapOf<String, ByteArray>()
    val directories = mutableSetOf<String>()
    val mtimes = mutableMapOf<String, Long>()
    var failReadsFor: String? = null
    var failWritesFor: String? = null
    var failListFor: String? = null
    var listCalls: Int = 0

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        listCalls++
        if (failListFor == normalized) throw BackendException("injected list failure")
        val prefix = if (normalized.isEmpty()) "" else "$normalized/"
        if (normalized.isNotEmpty()) {
            if (files.containsKey(normalized)) throw BackendException("not a directory: $path")
            val known = directories.contains(normalized) ||
                directories.any { it.startsWith(prefix) } ||
                files.keys.any { it.startsWith(prefix) }
            if (!known) throw NotFoundException("not found: $path")
        }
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
        throw NotFoundException("not found: $path")
    }

    override suspend fun read(path: String): ByteArray {
        if (path == failReadsFor) throw BackendException("injected read failure")
        return files[path]?.copyOf() ?: throw NotFoundException("not found: $path")
    }

    override suspend fun write(path: String, content: ByteArray) {
        if (path == failWritesFor) throw BackendException("injected write failure")
        files[path] = content.copyOf()
        val parent = Paths.parent(path)
        if (parent.isNotEmpty()) directories.add(parent)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (files.remove(normalized) != null) return
        if (!directories.contains(normalized)) return
        val prefix = "$normalized/"
        val populated = files.keys.any { it.startsWith(prefix) } ||
            directories.any { it.startsWith(prefix) }
        if (populated && !recursive) {
            throw BackendException("directory is not empty: $path")
        }
        files.keys.removeAll { it.startsWith(prefix) }
        directories.removeAll { it.startsWith(prefix) }
        directories.remove(normalized)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val bytes = files.remove(sourcePath) ?: throw NotFoundException("not found: $sourcePath")
        files[targetPath] = bytes
        val parent = Paths.parent(targetPath)
        if (parent.isNotEmpty()) directories.add(parent)
    }

    override suspend fun createDirectory(path: String) {
        directories.add(Paths.normalize(path))
    }
}
