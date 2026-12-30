package wattsync.core.local

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import androidx.documentfile.provider.DocumentFile
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.PARKED_SUFFIX
import wattsync.core.spi.STREAM_BUFFER_BYTES
import wattsync.core.spi.Streaming
import wattsync.core.spi.readAll

class SafLocalBackend(private val context: Context, private val root: DocumentFile) : Backend {

    companion object {
        private const val DIR_MIME_TYPE = "vnd.android.document/dir"
    }

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val dir = navigate(normalized) ?: throw NotFoundException("not found: $path")
        if (!dir.isDirectory) throw BackendException("not a directory: $path")
        val out = mutableListOf<FileEntry>()
        walk(dir, normalized, out)
        return out
    }

    private fun walk(dir: DocumentFile, prefix: String, out: MutableList<FileEntry>) {
        val children = try {
            dir.listFiles()
        } catch (e: Exception) {
            throw BackendException(
                "cannot list ${dir.name ?: dir.uri}: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
        for (child in children) {
            val name = child.name ?: throw BackendException("unreadable entry in ${dir.uri}")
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
        val file = navigate(Paths.normalize(path)) ?: throw NotFoundException("not found: $path")
        return FileMetadata(if (file.isFile) file.length() else 0, file.lastModified(), null, !file.isFile)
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
     * The same document through SAF, a buffer at a time.
     *
     * [read] and [write] go through this, so a streamed copy and a whole-file one cannot disagree; SAF's own buffered
     * streams are what keep the buffer size in one place.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            val file = navigate(Paths.normalize(path)) ?: throw NotFoundException("not found: $path")
            if (!file.isFile) throw BackendException("not a file: $path")
            val stream = context.contentResolver.openInputStream(file.uri)
                ?.let { BufferedInputStream(it, STREAM_BUFFER_BYTES) }
                ?: throw BackendException("cannot open: $path")
            return object : ByteSource {
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    stream.read(buffer, offset, length).let { if (it < 0) 0 else it }

                override suspend fun close() = stream.close()
            }
        }

        override suspend fun openSink(path: String): ByteSink {
            val normalized = Paths.normalize(path)
            val parent = ensureDirectory(Paths.parent(normalized))
                ?: throw BackendException("cannot create parent for: $path")
            val name = Paths.name(normalized)
            val file = parent.findFile(name)
                ?: parent.createFile("application/octet-stream", name)
                ?: throw BackendException("cannot create: $path")
            val stream = context.contentResolver.openOutputStream(file.uri, "wt")
                ?.let { BufferedOutputStream(it, STREAM_BUFFER_BYTES) }
                ?: throw BackendException("cannot write: $path")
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
                    runCatching { delete(normalized, recursive = false) }
                }
            }
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val file = navigate(Paths.normalize(path)) ?: return
        if (!recursive && file.isDirectory && file.listFiles().isNotEmpty()) {
            throw BackendException("directory is not empty: $path")
        }
        if (!file.delete()) throw BackendException("delete failed: $path")
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val source = navigate(Paths.normalize(sourcePath))
            ?: throw NotFoundException("not found: $sourcePath")
        val normalizedTarget = Paths.normalize(targetPath)
        if (normalizedTarget.isEmpty()) throw BackendException("cannot move onto the backend root")
        val parent = ensureDirectory(Paths.parent(normalizedTarget))
            ?: throw BackendException("cannot create parent for: $targetPath")
        val name = Paths.name(normalizedTarget)
        val existing = parent.findFile(name)
        if (existing == null || existing.uri == source.uri) {
            if (!source.renameTo(name)) throw BackendException("rename failed: $sourcePath -> $targetPath")
            return
        }
        val parkedName = "$name$PARKED_SUFFIX"
        parent.findFile(parkedName)?.delete()
        if (!existing.renameTo(parkedName)) {
            throw BackendException("cannot stage existing file: $targetPath")
        }
        if (!source.renameTo(name)) {
            existing.renameTo(parkedName)
            throw BackendException("rename failed: $sourcePath -> $targetPath")
        }
        parent.findFile(parkedName)?.delete()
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
