package wattsync.core.local

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.BackendInputStream
import wattsync.core.spi.BackendOutputStream
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.InputStreamBackendInputStream
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.OutputStreamBackendOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

class NioLocalBackend(private val root: File) : Backend {

    init {
        if (!root.exists()) {
            root.mkdirs()
        }
        require(root.isDirectory) { "root is not a directory: $root" }
    }

    override suspend fun list(path: String): List<FileEntry> {
        val dir = resolve(path)
        if (!dir.exists()) return emptyList()
        if (!dir.isDirectory) throw BackendException("not a directory: $path")
        val out = mutableListOf<FileEntry>()
        val visited = mutableSetOf<String>()
        walk(dir, out, visited)
        return out
    }

    private fun walk(dir: File, out: MutableList<FileEntry>, visited: MutableSet<String>) {
        if (!visited.add(dir.canonicalPath)) return
        val children = dir.listFiles() ?: throw BackendException("cannot list directory: $dir")
        for (child in children) {
            if (Files.isSymbolicLink(child.toPath())) continue
            val rel = child.relativeTo(root).path.replace(File.separatorChar, '/')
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
                walk(child, out, visited)
            }
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val file = resolve(path)
        if (!file.exists()) throw NotFoundException("not found: $path")
        return FileMetadata(if (file.isFile) file.length() else 0, file.lastModified(), null, file.isDirectory)
    }

    override suspend fun read(path: String): ByteArray {
        val file = resolve(path)
        if (!file.exists()) throw NotFoundException("not found: $path")
        if (!file.isFile) throw BackendException("not a file: $path")
        return file.readBytes()
    }

    override suspend fun write(path: String, content: ByteArray) {
        val file = resolve(path)
        file.parentFile?.mkdirs()
        file.writeBytes(content)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val file = resolve(path)
        if (!file.exists()) return
        val deleted = if (recursive) file.deleteRecursively() else file.delete()
        if (!deleted && file.exists()) throw BackendException("delete failed: $path")
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val src = resolve(sourcePath)
        val dst = resolve(targetPath)
        if (!src.exists()) throw NotFoundException("move source not found: $sourcePath")
        dst.parentFile?.mkdirs()
        Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    override suspend fun createDirectory(path: String) {
        val dir = resolve(path)
        if (!dir.exists() && !dir.mkdirs()) throw BackendException("mkdir failed: $path")
    }

    override suspend fun openInputStream(path: String): BackendInputStream {
        val file = resolve(path)
        if (!file.exists()) throw NotFoundException("not found: $path")
        if (!file.isFile) throw BackendException("not a file: $path")
        return InputStreamBackendInputStream(FileInputStream(file))
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        val file = resolve(path)
        file.parentFile?.mkdirs()
        return OutputStreamBackendOutputStream(FileOutputStream(file))
    }

    private fun resolve(path: String): File {
        val normalized = Paths.normalize(path)
        val file = if (normalized.isEmpty()) root else File(root, normalized.replace('/', File.separatorChar))
        val canonicalRoot = root.canonicalFile
        val canonical = file.canonicalFile
        if (canonical != canonicalRoot &&
            !canonical.path.startsWith(canonicalRoot.path + File.separator)
        ) {
            throw BackendException("path escapes root: $path")
        }
        if (Files.isSymbolicLink(file.toPath()) && !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw NotFoundException("not found: $path")
        }
        return file
    }
}
