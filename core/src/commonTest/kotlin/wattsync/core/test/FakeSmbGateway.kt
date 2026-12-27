package wattsync.core.test

import java.io.ByteArrayOutputStream
import wattsync.core.smb.SmbApiException
import wattsync.core.smb.SmbEntry
import wattsync.core.smb.SmbFailureKind
import wattsync.core.smb.SmbGateway
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * An SMB share in memory, with the behaviour of one.
 *
 * It exists so `BackendConformance` can measure `SmbBackend` — recursion, the confined root, staging and parking,
 * absent versus unreadable — without a server, the way `FakeMegaGateway` measures `MegaBackend`. It is deliberately
 * *hostile* in the places a real share is: names are case-insensitive, a folder that is not empty refuses a plain
 * delete, writing into a missing folder is a path error rather than a new folder, and any operation can be made to
 * answer with a status or to drop the connection.
 *
 * Paths are share-relative, `/`-separated, and `""` is the share root, matching [SmbGateway].
 */
class FakeSmbGateway(private val caseInsensitive: Boolean = true) : SmbGateway {

    class Node(
        val path: String,
        val isDirectory: Boolean,
        var content: ByteArray = ByteArray(0),
        var modifiedAtEpochMillis: Long? = BASE_TIME,
        val isReparsePoint: Boolean = false,
    )

    private class Pending(val operation: String?, val failure: Throwable, var remaining: Int)

    private val nodes = linkedMapOf<String, Node>().apply { put(key(""), Node("", isDirectory = true)) }
    private val pending = mutableListOf<Pending>()

    /** Paths whose every read-like operation answers `ACCESS_DENIED`: the "exists but cannot be read" case. */
    val denied = mutableSetOf<String>()

    /** Paths whose every write-like operation answers `SHARING_VIOLATION`: a file open in another program. */
    val sharingViolations = mutableSetOf<String>()

    /** Whether the server refuses to replace an existing target in one request, as Windows does for an open file. */
    var refuseReplace: Boolean = false

    /** Every operation this gateway was asked for, as `"write a/b.txt"`, for asserting what a retry did. */
    val operations = mutableListOf<String>()

    var closeCount: Int = 0
        private set

    /** Queues a failure for the next operation whose name starts with [operation]. */
    fun failNext(failure: Throwable, operation: String? = null, times: Int = 1) {
        pending.add(Pending(operation, failure, times))
    }

    fun put(path: String, content: ByteArray) {
        val normalized = normalize(path)
        nodes[key(normalized)] = Node(normalized, isDirectory = false, content = content.copyOf())
        ensureAncestors(normalized)
    }

    fun mkdirs(path: String) {
        val normalized = normalize(path)
        var current = ""
        for (segment in normalized.split('/').filter { it.isNotEmpty() }) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (!nodes.containsKey(key(current))) nodes[key(current)] = Node(current, isDirectory = true)
        }
    }

    /** Seeds a directory that is really a symlink or a junction, which a listing must not follow. */
    fun putReparsePoint(path: String, isDirectory: Boolean = true) {
        val normalized = normalize(path)
        ensureAncestors(normalized)
        nodes[key(normalized)] = Node(normalized, isDirectory = isDirectory, isReparsePoint = true)
    }

    fun contentOf(path: String): ByteArray? = nodes[key(normalize(path))]?.content?.copyOf()

    fun exists(path: String): Boolean = nodes.containsKey(key(normalize(path)))

    fun paths(): Set<String> = nodes.values.map { it.path }.filter { it.isNotEmpty() }.toSet()

    /** The scratch files a write or a replace left behind, which should be none. */
    fun leftovers(): List<String> = paths().filter {
        it.contains(".wattsync-tmp-") || it.endsWith(".wattsync-staged") || it.endsWith(".wattsync-parked")
    }

    override suspend fun children(path: String): List<SmbEntry> {
        val normalized = normalize(path)
        record("children", normalized)
        val self = nodes[key(normalized)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_NAME_NOT_FOUND, "not found: $path")
        if (!self.isDirectory) throw SmbApiException(SmbFailureKind.NOT_A_DIRECTORY, "not a directory: $path")
        denyIfListed(normalized)
        return descendantsOf(normalized).map { child ->
            SmbEntry(
                path = child.path,
                isDirectory = child.isDirectory,
                sizeBytes = if (child.isDirectory) null else child.content.size.toLong(),
                modifiedAtEpochMillis = child.modifiedAtEpochMillis,
                isReparsePoint = child.isReparsePoint,
            )
        }
    }

    override suspend fun stat(path: String): SmbEntry? {
        val normalized = normalize(path)
        record("stat", normalized)
        val node = nodes[key(normalized)] ?: return null
        return SmbEntry(
            path = node.path,
            isDirectory = node.isDirectory,
            sizeBytes = if (node.isDirectory) null else node.content.size.toLong(),
            modifiedAtEpochMillis = node.modifiedAtEpochMillis,
            isReparsePoint = node.isReparsePoint,
        )
    }

    override suspend fun read(path: String): ByteArray {
        val normalized = normalize(path)
        record("read", normalized)
        val node = nodes[key(normalized)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_NAME_NOT_FOUND, "not found: $path")
        if (node.isDirectory) throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        denyIfListed(normalized)
        return node.content.copyOf()
    }

    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray {
        val normalized = normalize(path)
        record("readRange", normalized)
        val node = nodes[key(normalized)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_NAME_NOT_FOUND, "not found: $path")
        if (node.isDirectory) throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        denyIfListed(normalized)
        if (offset >= node.content.size) return ByteArray(0)
        val from = offset.toInt()
        val to = minOf(node.content.size, from + length)
        return node.content.copyOfRange(from, to)
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = normalize(path)
        record("write", normalized)
        val existing = nodes[key(normalized)]
        if (existing != null && existing.isDirectory) {
            throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        }
        if (sharingViolations.any { it.equalsKey(normalized) }) {
            throw SmbApiException(SmbFailureKind.SHARING_VIOLATION, "sharing violation on $path")
        }
        val parent = parentOf(normalized)
        val parentNode = nodes[key(parent)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_PATH_NOT_FOUND, "no such folder: $parent")
        if (!parentNode.isDirectory) {
            throw SmbApiException(SmbFailureKind.NOT_A_DIRECTORY, "not a folder: $parent")
        }
        nodes[key(normalized)] = Node(normalized, isDirectory = false, content = content.copyOf())
    }

    /**
     * A handle over the node's bytes, read at an offset.
     *
     * The bytes are captured at open, which is what a handle over a file being replaced underneath looks like: a small
     * extra copy in a test double, and nothing a real share does.
     */
    override suspend fun openSource(path: String): ByteSource {
        val normalized = normalize(path)
        record("openSource", normalized)
        val node = nodes[key(normalized)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_NAME_NOT_FOUND, "not found: $path")
        if (node.isDirectory) throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        denyIfListed(normalized)
        val content = node.content.copyOf()
        var position = 0
        var closed = false
        return object : ByteSource {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (closed) return 0
                val remaining = content.size - position
                if (remaining <= 0) return 0
                val take = minOf(length, remaining)
                content.copyInto(buffer, offset, position, position + take)
                position += take
                return take
            }

            override suspend fun close() {
                closed = true
            }
        }
    }

    /** A buffer that becomes the file at close, and leaves nothing at abort — what a share does with a truncate-and-write. */
    override suspend fun openSink(path: String): ByteSink {
        val normalized = normalize(path)
        record("openSink", normalized)
        val existing = nodes[key(normalized)]
        if (existing != null && existing.isDirectory) {
            throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        }
        if (sharingViolations.any { it.equalsKey(normalized) }) {
            throw SmbApiException(SmbFailureKind.SHARING_VIOLATION, "sharing violation on $path")
        }
        val parent = parentOf(normalized)
        val parentNode = nodes[key(parent)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_PATH_NOT_FOUND, "no such folder: $parent")
        if (!parentNode.isDirectory) {
            throw SmbApiException(SmbFailureKind.NOT_A_DIRECTORY, "not a folder: $parent")
        }
        val staged = ByteArrayOutputStream()
        var finished = false
        return object : ByteSink {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                staged.write(buffer, offset, length)
            }

            override suspend fun flush() = Unit

            override suspend fun close() {
                if (finished) return
                finished = true
                nodes[key(normalized)] = Node(normalized, isDirectory = false, content = staged.toByteArray())
            }

            override suspend fun abort() {
                if (finished) return
                finished = true
                nodes[key(normalized)]?.let { if (!it.isDirectory) nodes.remove(key(normalized)) }
            }
        }
    }

    override suspend fun rename(sourcePath: String, targetPath: String, replaceExisting: Boolean): Boolean {
        val source = normalize(sourcePath)
        val target = normalize(targetPath)
        record("rename", "$source -> $target")
        val node = nodes[key(source)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_NAME_NOT_FOUND, "not found: $source")
        val parent = parentOf(target)
        if (!nodes.containsKey(key(parent))) {
            throw SmbApiException(SmbFailureKind.OBJECT_PATH_NOT_FOUND, "no such folder: $parent")
        }
        val existing = nodes[key(target)]
        if (existing != null) {
            if (!replaceExisting) {
                throw SmbApiException(SmbFailureKind.OBJECT_NAME_COLLISION, "already there: $target")
            }
            if (refuseReplace) return false
            if (existing.isDirectory) {
                throw SmbApiException(SmbFailureKind.OBJECT_NAME_COLLISION, "a folder is there: $target")
            }
        }
        nodes.remove(key(source))
        val moved = Node(target, node.isDirectory, node.content, node.modifiedAtEpochMillis, node.isReparsePoint)
        nodes[key(target)] = moved
        if (node.isDirectory) {
            val prefix = key("$source/")
            val descendants = nodes.entries.filter { it.key.startsWith(prefix) }.map { it.value }
            for (descendant in descendants) {
                nodes.remove(key(descendant.path))
                val rebased = target + descendant.path.removePrefix(source)
                nodes[key(rebased)] = Node(
                    rebased,
                    descendant.isDirectory,
                    descendant.content,
                    descendant.modifiedAtEpochMillis,
                    descendant.isReparsePoint,
                )
            }
        }
        return true
    }

    override suspend fun remove(path: String, recursive: Boolean) {
        val normalized = normalize(path)
        record("remove", normalized)
        val node = nodes[key(normalized)]
            ?: throw SmbApiException(SmbFailureKind.OBJECT_NAME_NOT_FOUND, "not found: $path")
        if (sharingViolations.any { it.equalsKey(normalized) }) {
            throw SmbApiException(SmbFailureKind.SHARING_VIOLATION, "sharing violation on $path")
        }
        if (node.isDirectory) {
            if (descendantsOf(normalized).isNotEmpty() && !recursive) {
                throw SmbApiException(SmbFailureKind.DIRECTORY_NOT_EMPTY, "not empty: $path")
            }
            val prefix = key("$normalized/")
            nodes.keys.filter { it.startsWith(prefix) }.forEach { nodes.remove(it) }
        }
        nodes.remove(key(normalized))
    }

    override suspend fun mkdir(path: String) {
        val normalized = normalize(path)
        record("mkdir", normalized)
        if (nodes.containsKey(key(normalized))) {
            throw SmbApiException(SmbFailureKind.OBJECT_NAME_COLLISION, "already there: $path")
        }
        val parent = parentOf(normalized)
        if (!nodes.containsKey(key(parent))) {
            throw SmbApiException(SmbFailureKind.OBJECT_PATH_NOT_FOUND, "no such folder: $parent")
        }
        nodes[key(normalized)] = Node(normalized, isDirectory = true)
    }

    override suspend fun close() {
        closeCount++
    }

    private fun denyIfListed(normalized: String) {
        if (denied.any { it.equalsKey(normalized) }) {
            throw SmbApiException(SmbFailureKind.ACCESS_DENIED, "access denied: $normalized")
        }
    }

    private fun record(operation: String, path: String) {
        val queued = pending.firstOrNull { it.remaining > 0 && (it.operation == null || operation == it.operation) }
        if (queued != null) {
            queued.remaining--
            operations.add("$operation $path")
            throw queued.failure
        }
        operations.add("$operation $path")
    }

    private fun descendantsOf(directory: String): List<Node> {
        val prefix = key(if (directory.isEmpty()) "" else "$directory/")
        return nodes.entries
            .filter { it.key != key(directory) && it.key.startsWith(prefix) }
            .filter { key(parentOf(it.value.path)) == key(directory) }
            .map { it.value }
    }

    private fun ensureAncestors(path: String) {
        var current = parentOf(path)
        while (current.isNotEmpty()) {
            if (!nodes.containsKey(key(current))) nodes[key(current)] = Node(current, isDirectory = true)
            current = parentOf(current)
        }
    }

    private fun parentOf(path: String): String = path.substringBeforeLast('/', "")

    private fun normalize(path: String): String = wattsync.core.paths.Paths.normalize(path)

    private fun key(path: String): String = if (caseInsensitive) path.lowercase() else path

    private fun String.equalsKey(other: String): Boolean = key(this) == key(other)

    companion object {
        const val BASE_TIME: Long = 1_700_000_000_000L
    }
}
