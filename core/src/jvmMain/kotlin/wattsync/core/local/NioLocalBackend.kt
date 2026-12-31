package wattsync.core.local

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.STREAM_BUFFER_BYTES
import wattsync.core.spi.Streaming
import wattsync.core.spi.readAll
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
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
        if (!dir.exists()) throw NotFoundException("not found: $path")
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
        val source = streaming.openSource(path)
        return try {
            source.readAll()
        } finally {
            source.close()
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        val sink = streaming.openSink(path)
        try {
            sink.write(content, 0, content.size)
            sink.close()
        } catch (e: Throwable) {
            sink.abort()
            throw e
        }
    }

    /**
     * The same file on disk, a buffer at a time.
     *
     * [read] and [write] go through this, so there is one implementation of each direction and a streamed copy cannot
     * disagree with a whole-file one: the only difference is who holds the buffer.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            val file = resolve(path)
            if (!file.exists()) throw NotFoundException("not found: $path")
            if (!file.isFile) throw BackendException("not a file: $path")
            val stream = BufferedInputStream(file.inputStream(), STREAM_BUFFER_BYTES)
            return object : ByteSource {
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    stream.read(buffer, offset, length).let { if (it < 0) 0 else it }

                override suspend fun close() = stream.close()
            }
        }

        override suspend fun openSink(path: String): ByteSink {
            val file = resolve(path)
            file.parentFile?.mkdirs()
            val stream = BufferedOutputStream(file.outputStream(), STREAM_BUFFER_BYTES)
            return object : ByteSink {
                private var finished = false

                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) =
                    stream.write(buffer, offset, length)

                override suspend fun flush() = stream.flush()

                override suspend fun close() {
                    if (finished) return
                    finished = true
                    stream.close()
                }

                override suspend fun abort() {
                    // A sink that already closed has finished its write: the file is what the caller asked for, so
                    // abandoning a finished stream is a no-op rather than a delete of the file that was just written.
                    if (finished) return
                    finished = true
                    runCatching { stream.close() }
                    file.delete()
                }
            }
        }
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
