package wattsync.core.test

import wattsync.core.proton.ProtonDriveGateway
import wattsync.core.proton.ProtonDriveNode
import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * An in-memory Proton Drive account.
 *
 * It is what lets `ProtonDriveBackend` be measured by `BackendConformance` without the SDK, its
 * native libraries or an account: the same rules have to hold whether the nodes come from here or
 * from a real server. [failChildrenFor] is the "exists but cannot be read" state the suite asks for.
 *
 * Proton identifies nodes by UID, so the fake derives a stable one from the path: nothing under test
 * reads it, but a node without an identity would let a real adapter's contract slip past this file.
 */
class FakeProtonDriveGateway : ProtonDriveGateway {

    val files = mutableMapOf<String, ByteArray>()
    val directories = mutableSetOf<String>()
    var failChildrenFor: String? = null
    var connectFailure: String? = null
    var connected = false
        private set
    var closed = false
        private set

    override suspend fun connect() {
        connectFailure?.let { throw BackendException(it) }
        connected = true
    }

    override suspend fun node(path: String): ProtonDriveNode? {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return ProtonDriveNode("", true, 0, null, UID_ROOT)
        directories.firstOrNull { it == normalized }?.let { return ProtonDriveNode(it, true, 0, null, uidFor(it)) }
        files[normalized]?.let { return ProtonDriveNode(normalized, false, it.size.toLong(), MODIFIED_AT, uidFor(normalized)) }
        return null
    }

    /** How many downloads a run asked for, which is what a witness must not add to. */
    var downloadCalls: Int = 0
        private set

    override suspend fun contentDigest(path: String): String? {
        val normalized = Paths.normalize(path)
        if (directories.contains(normalized)) return null
        val bytes = files[normalized] ?: return null
        return "manifest-" + bytes.contentHashCode().toUInt().toString(16)
    }

    override suspend fun children(path: String): List<ProtonDriveNode> {
        val normalized = Paths.normalize(path)
        if (normalized == failChildrenFor) {
            throw BackendException("injected listing failure for $normalized")
        }
        if (normalized.isNotEmpty() && node(normalized)?.isDirectory != true) {
            throw NotFoundException("not found: $path")
        }
        val prefix = if (normalized.isEmpty()) "" else "$normalized/"
        val childDirectories = directories.filter { it.startsWith(prefix) && it != normalized }
            .map { it.removePrefix(prefix) }
            .filter { it.isNotEmpty() && !it.contains('/') }
            .map { ProtonDriveNode("$prefix$it", true, 0, null, uidFor("$prefix$it")) }
        val childFiles = files.filterKeys { it.startsWith(prefix) }
            .map { it.key.removePrefix(prefix) to it.value }
            .filter { it.first.isNotEmpty() && !it.first.contains('/') }
            .map { (name, content) -> ProtonDriveNode("$prefix$name", false, content.size.toLong(), MODIFIED_AT, uidFor("$prefix$name")) }
        return childDirectories + childFiles
    }

    override suspend fun download(path: String): ByteArray {
        downloadCalls += 1
        val normalized = Paths.normalize(path)
        if (node(normalized)?.isDirectory == true) throw BackendException("not a file: $path")
        return files[normalized] ?: throw NotFoundException("not found: $path")
    }

    override suspend fun upload(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the Proton Drive root")
        if (directories.contains(normalized)) throw BackendException("not a file: $path")
        files[normalized] = content
    }

    override suspend fun createFolder(path: String) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        directories.add(normalized)
    }

    override suspend fun remove(path: String) {
        val normalized = Paths.normalize(path)
        val prefix = "$normalized/"
        directories.removeAll { it == normalized || it.startsWith(prefix) }
        files.keys.removeAll { it == normalized || it.startsWith(prefix) }
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        val sourceNode = node(source) ?: throw NotFoundException("not found: $sourcePath")
        remove(target)
        if (sourceNode.isDirectory) {
            directories.add(target)
            directories.filter { it.startsWith("$source/") }.toList().forEach { child ->
                directories.add(target + child.removePrefix(source))
            }
            files.filterKeys { it.startsWith("$source/") }.toMap().forEach { (child, content) ->
                files[target + child.removePrefix(source)] = content
                files.remove(child)
            }
            directories.removeAll { it == source || it.startsWith("$source/") }
        } else {
            files[target] = files.remove(source) ?: throw NotFoundException("not found: $sourcePath")
        }
    }

    override suspend fun close() {
        closed = true
    }

    private fun uidFor(path: String) = "uid:" + path.hashCode().toString(16)

    private companion object {
        const val MODIFIED_AT = 1_700_000_000_000L
        const val UID_ROOT = "uid:root"
    }

    override suspend fun openSource(path: String): ByteSource {
        val normalized = Paths.normalize(path)
        val bytes = files[normalized] ?: throw NotFoundException("not found: $normalized")
        return object : ByteSource {
            private var position = 0

            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= bytes.size) return 0
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }

            override suspend fun close() {
                position = bytes.size
            }
        }
    }

    override suspend fun openSink(path: String): ByteSink {
        val normalized = Paths.normalize(path)
        val chunks = mutableListOf<ByteArray>()
        return object : ByteSink {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                chunks += buffer.copyOfRange(offset, offset + length)
            }

            override suspend fun flush() = Unit

            override suspend fun close() {
                files[normalized] = chunks.fold(ByteArray(0)) { whole, chunk -> whole + chunk }
                chunks.clear()
            }

            override suspend fun abort() {
                chunks.clear()
            }
        }
    }
}
