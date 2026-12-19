package wattsync.core.local

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata

class SafLocalBackend(private val context: Context, private val root: DocumentFile) : Backend {

    companion object {
        private const val DIR_MIME_TYPE = "vnd.android.document/dir"
    }

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val dir = navigate(normalized) ?: return emptyList()
        val out = mutableListOf<FileEntry>()
        walk(dir, normalized, out)
        return out
    }

    private fun walk(dir: DocumentFile, prefix: String, out: MutableList<FileEntry>) {
        val children = try {
            dir.listFiles()
        } catch (e: Exception) {
            emptyArray()
        }
        for (child in children) {
            val name = child.name ?: continue
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            out.add(
                FileEntry(
                    rel,
                    child.isDirectory,
                    if (child.isFile) child.length() else null,
                    child.lastModified(),
                    null,
                ),
            )
            if (child.isDirectory) {
                walk(child, rel, out)
            }
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val file = navigate(Paths.normalize(path)) ?: throw BackendException("not found: $path")
        return FileMetadata(if (file.isFile) file.length() else 0, file.lastModified(), null, !file.isFile)
    }

    override suspend fun read(path: String): ByteArray {
        val file = navigate(Paths.normalize(path)) ?: throw BackendException("not found: $path")
        if (!file.isFile) throw BackendException("not a file: $path")
        return context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
            ?: throw BackendException("cannot open: $path")
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val parent = ensureDirectory(Paths.parent(normalized))
            ?: throw BackendException("cannot create parent for: $path")
        val name = Paths.name(normalized)
        val file = parent.findFile(name)
            ?: parent.createFile("application/octet-stream", name)
            ?: throw BackendException("cannot create: $path")
        context.contentResolver.openOutputStream(file.uri, "rwt")?.use { it.write(content) }
            ?: throw BackendException("cannot write: $path")
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val file = navigate(Paths.normalize(path)) ?: return
        if (!file.delete()) throw BackendException("delete failed: $path")
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val src = navigate(Paths.normalize(sourcePath))
            ?: throw BackendException("not found: $sourcePath")
        val normalizedTarget = Paths.normalize(targetPath)
        val parent = ensureDirectory(Paths.parent(normalizedTarget))
            ?: throw BackendException("cannot create parent for: $targetPath")
        val name = Paths.name(normalizedTarget)
        val existing = parent.findFile(name)
        if (existing != null && existing.uri != src.uri && !existing.delete()) {
            throw BackendException("cannot overwrite: $targetPath")
        }
        if (!src.renameTo(name)) {
            throw BackendException("rename failed: $sourcePath -> $targetPath")
        }
    }

    override suspend fun createDirectory(path: String) {
        if (ensureDirectory(Paths.normalize(path)) == null) {
            throw BackendException("mkdir failed: $path")
        }
    }

    private fun navigate(path: String): DocumentFile? {
        if (path.isEmpty()) return root
        var current = root
        for (segment in path.split('/')) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }

    private fun ensureDirectory(path: String): DocumentFile? {
        if (path.isEmpty()) return root
        var current = root
        for (segment in path.split('/')) {
            current = current.findFile(segment)
                ?: current.createFile(DIR_MIME_TYPE, segment)
                ?: return null
        }
        return current
    }
}
