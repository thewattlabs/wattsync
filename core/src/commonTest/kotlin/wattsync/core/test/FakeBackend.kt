package wattsync.core.test

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.Change
import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.Streaming

/**
 * An in-memory backend.
 *
 * [exposesFeed] is what a test uses to choose a backend without a change feed — a plain directory, or a
 * protocol that cannot say what changed. The feed keeps recording either way, because the mutations are the
 * same; what changes is whether the engines are told it exists, and a suite that measures scanning asks for
 * a backend that does not advertise one.
 */
class FakeBackend(private val exposesFeed: Boolean = true) : Backend {
    val files = mutableMapOf<String, ByteArray>()
    val directories = mutableSetOf<String>()
    val mtimes = mutableMapOf<String, Long>()
    var failReadsFor: String? = null
    var failWritesFor: String? = null
    var failListFor: String? = null
    var listCalls: Int = 0

    /**
     * Every range asked for, in order, as `offset to length`.
     *
     * A resumed `FULL` pass is meant to read only the part it resumed at, and the requests are how that is provable: a
     * pass that opened the file and skipped would still have moved the bytes.
     */
    val rangeRequests = mutableListOf<Pair<Long, Int>>()

    /**
     * The feed of everything this backend did, as a service with an event log would report it.
     *
     * Wired into the mutations below rather than left for a test to script by hand: "a write shows up as
     * `Created` and a delete as `Deleted`" is a property of the contract, and the conformance suite has to
     * be able to ask it of this backend the same way it will ask it of Proton.
     */
    val feed = ScriptedChangeFeed()

    override val changeFeed: ChangeFeed? get() = if (exposesFeed) feed else null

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

    /**
     * A range read, which the kernel, a real file and this double all support.
     *
     * The integrity check's `SAMPLE` depth is measured against this, so the double has to answer it the way a plain
     * filesystem does: the bytes at the offset asked for, and never the whole file pretending to be a range.
     */
    /**
     * The in-memory stream, with the two failures a stream can have and a whole-file read cannot.
     *
     * [failAfterBytesServed] and [failAfterBytesWritten] exist because the interesting streaming bug is the one that
     * happens halfway: a test that only ever fails at the beginning proves nothing about a partial file.
     */
    var failAfterBytesServed: Int? = null
    var failAfterBytesWritten: Int? = null

    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            if (path == failReadsFor) throw BackendException("injected read failure")
            val normalized = Paths.normalize(path)
            val bytes = files[normalized]?.copyOf() ?: throw NotFoundException("not found: $path")
            return object : ByteSource {
                private var offset = 0
                private var closed = false

                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (length <= 0) return 0
                    val limit = failAfterBytesServed
                    if (limit != null && this.offset >= limit) {
                        throw BackendException("injected mid-stream read failure")
                    }
                    val remaining = bytes.size - this.offset
                    if (remaining <= 0) return 0
                    var take = minOf(length, remaining)
                    if (limit != null) take = minOf(take, limit - this.offset)
                    if (take <= 0) throw BackendException("injected mid-stream read failure")
                    bytes.copyInto(buffer, offset, this.offset, this.offset + take)
                    this.offset += take
                    return take
                }

                override suspend fun close() {
                    closed = true
                }

                override fun toString(): String = "FakeByteSource(${normalized}, closed=$closed)"
            }
        }

        override suspend fun openSink(path: String): ByteSink {
            if (path == failWritesFor) throw BackendException("injected write failure")
            val normalized = Paths.normalize(path)
            return object : ByteSink {
                private var buffer = ByteArray(1024)
                private var size = 0
                private var finished = false
                private var written = 0

                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                    if (finished) throw BackendException("sink already finished: $normalized")
                    failAfterBytesWritten?.let { limit ->
                        if (written + length > limit) {
                            throw BackendException("injected mid-stream write failure")
                        }
                    }
                    if (size + length > this.buffer.size) {
                        var next = this.buffer.size * 2
                        while (next < size + length) next *= 2
                        this.buffer = this.buffer.copyOf(next)
                    }
                    buffer.copyInto(this.buffer, size, offset, offset + length)
                    size += length
                    written += length
                }

                override suspend fun flush() = Unit

                override suspend fun close() {
                    if (finished) return
                    finished = true
                    this@FakeBackend.write(normalized, buffer.copyOf(size))
                }

                override suspend fun abort() {
                    finished = true
                }
            }
        }
    }

    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray? {
        if (length <= 0) return ByteArray(0)
        rangeRequests += offset to length
        if (path == failReadsFor) throw BackendException("injected read failure")
        val bytes = files[Paths.normalize(path)] ?: throw NotFoundException("not found: $path")
        if (offset >= bytes.size) return ByteArray(0)
        val from = offset.toInt()
        val to = minOf(bytes.size, from + length)
        return bytes.copyOfRange(from, to)
    }

    override suspend fun write(path: String, content: ByteArray) {
        if (path == failWritesFor) throw BackendException("injected write failure")
        val existed = files.containsKey(path)
        files[path] = content.copyOf()
        feed.record(if (existed) Change.Updated(path) else Change.Created(path))
        val parent = Paths.parent(path)
        if (parent.isNotEmpty()) directories.add(parent)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (files.remove(normalized) != null) {
            feed.record(Change.Deleted(normalized))
            return
        }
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
        feed.record(Change.Deleted(normalized))
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val bytes = files.remove(sourcePath) ?: throw NotFoundException("not found: $sourcePath")
        files[targetPath] = bytes
        val parent = Paths.parent(targetPath)
        if (parent.isNotEmpty()) directories.add(parent)
        feed.record(Change.Moved(path = targetPath, from = sourcePath))
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        directories.add(normalized)
        feed.record(Change.Created(normalized))
    }
}
