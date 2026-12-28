package wattsync.core.test

import wattsync.core.mega.MegaGateway
import wattsync.core.mega.MegaMounts
import wattsync.core.mega.MegaNode
import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * An in-memory MEGA account.
 *
 * It is what lets `MegaBackend` be measured by `BackendConformance` without the SDK, the native
 * library or an account: the same rules have to hold whether the nodes come from here or from a real
 * server. [failChildrenFor] is the "exists but cannot be read" state the suite asks for.
 *
 * [share] mounts a folder another account shares in, under the reserved `in-shares/<owner>/<name>`
 * address the real adapter uses, so the namespace is covered without an account. Clearing [shares]
 * models a revoked share: its paths stay in the maps but stop resolving, which is the state a run
 * after a revoked invitation has to survive.
 */
class FakeMegaGateway : MegaGateway {

    data class FakeShare(val owner: String, val name: String) {
        val address: String get() = MegaMounts.address(owner, name)
    }

    val files = mutableMapOf<String, ByteArray>()
    val directories = mutableSetOf<String>()
    val shares = mutableListOf<FakeShare>()

    var failChildrenFor: String? = null
    var connectFailure: String? = null
    var connected = false
        private set
    var closed = false
        private set

    /**
     * MEGA's `sc` counter, which every mutation here moves the way the server moves it.
     *
     * [changeElsewhere] is the other client: it moves the counter without touching anything in this fake, which is
     * exactly what the feed cannot tell apart from a real change.
     */
    var sc: Long = 1
        private set

    /** How many `fetchNodes` a run asked for, which is what [connect] stands in for. */
    var connectCalls: Int = 0
        private set

    /** How many listings [children] answered, which is what a walk of the tree costs. */
    var childrenCalls: Int = 0
        private set

    /** Models a session MEGA reports no counter for: the gateway has to say "I cannot tell" rather than guess. */
    var unavailableSequence: Boolean = false

    fun changeElsewhere() {
        sc += 1
    }

    private fun changed() {
        sc += 1
    }

    /** Mounts what [owner] shares as [name], with [content] seeded as `relative path` to text. */
    fun share(owner: String, name: String, content: Map<String, String> = emptyMap()): String {
        val mounted = FakeShare(owner, name)
        shares.add(mounted)
        directories.add(mounted.address)
        content.forEach { (relative, text) ->
            files["${mounted.address}/$relative"] = text.encodeToByteArray()
        }
        return mounted.address
    }

    override suspend fun connect() {
        connectCalls += 1
        connectFailure?.let { throw BackendException(it) }
        connected = true
    }

    override suspend fun sequenceNumber(): Long? = sc.takeUnless { unavailableSequence }

    override suspend fun node(path: String): MegaNode? {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return MegaNode("", true, 0, null)
        if (!mountExists(normalized)) return null
        directories.firstOrNull { it == normalized }?.let { return MegaNode(it, true, 0, null) }
        files[normalized]?.let { return MegaNode(normalized, false, it.size.toLong(), MODIFIED_AT) }
        return null
    }

    override suspend fun children(path: String): List<MegaNode> {
        childrenCalls += 1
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
            .map { MegaNode("$prefix$it", true, 0, null) }
        val childFiles = files.filterKeys { it.startsWith(prefix) }
            .map { it.key.removePrefix(prefix) to it.value }
            .filter { it.first.isNotEmpty() && !it.first.contains('/') }
            .map { (name, content) -> MegaNode("$prefix$name", false, content.size.toLong(), MODIFIED_AT) }
        return childDirectories + childFiles
    }

    /** How many downloads a run asked for, which is what a witness must not add to. */
    var downloadCalls: Int = 0
        private set

    override suspend fun fingerprint(path: String): String? {
        val normalized = Paths.normalize(path)
        if (directories.contains(normalized)) return null
        val bytes = files[normalized] ?: return null
        return "crc64-" + bytes.contentHashCode().toUInt().toString(16)
    }

    override suspend fun download(path: String): ByteArray {
        downloadCalls += 1
        val normalized = Paths.normalize(path)
        if (node(normalized)?.isDirectory == true) throw BackendException("not a file: $path")
        return files[normalized] ?: throw NotFoundException("not found: $path")
    }

    override suspend fun upload(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the MEGA root")
        if (directories.contains(normalized)) throw BackendException("not a file: $path")
        files[normalized] = content
        changed()
    }

    override suspend fun createFolder(path: String) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        directories.add(normalized)
        changed()
    }

    override suspend fun remove(path: String) {
        val normalized = Paths.normalize(path)
        val prefix = "$normalized/"
        directories.removeAll { it == normalized || it.startsWith(prefix) }
        files.keys.removeAll { it == normalized || it.startsWith(prefix) }
        changed()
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
        changed()
    }

    /**
     * A file here is already in memory, so all this fake has to do is hand it over a buffer at a time.
     *
     * The real gateway stages to disk because the SDK writes there; the engine above it cannot tell the difference, which
     * is the point of the interface being these two calls rather than a temporary file.
     */
    override suspend fun openSource(path: String): ByteSource {
        val normalized = Paths.normalize(path)
        val bytes = files[normalized] ?: throw NotFoundException("not found: $path")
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
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty() && parent !in directories && files.keys.none { it.startsWith("$parent/") }) {
            throw BackendException("missing MEGA folder: $parent")
        }
        val chunks = mutableListOf<ByteArray>()
        return object : ByteSink {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                chunks += buffer.copyOfRange(offset, offset + length)
            }

            override suspend fun flush() = Unit

            override suspend fun close() {
                files[normalized] = chunks.fold(ByteArray(0)) { whole, chunk -> whole + chunk }
                chunks.clear()
                changed()
            }

            override suspend fun abort() {
                chunks.clear()
            }
        }
    }

    override suspend fun close() {
        closed = true
    }

    /** A path under the prefix resolves only while the share it names is still mounted. */
    private fun mountExists(path: String): Boolean {
        val mounted = MegaMounts.parse(path) ?: return true
        return shares.any { it.owner == mounted.owner && it.name == mounted.name }
    }

    private companion object {
        const val MODIFIED_AT = 1_700_000_000_000L
    }
}
