package wattsync.core.mega

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ContentWitness
import wattsync.core.spi.ProviderDigest
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.Streaming

/**
 * The MEGA side of a pair, over [`MegaGateway`].
 *
 * The SDK keeps the whole node tree in memory after a login, so listing here is a walk over the
 * gateway rather than a network round trip per folder — but the walk and the rules around it are
 * this class's, not the adapter's, so `BackendConformance` can measure them without the SDK.
 *
 * [rootPath] scopes the pair to a folder inside the account: every path the engine sees is relative
 * to it, and nothing outside it is listed, read or deleted. Without that, a pair pointed at
 * `/backup` would sync the user's whole drive.
 */
class MegaBackend(
    private val gateway: MegaGateway,
    private val rootPath: String = "",
    private val accountId: String = "",
) : Backend {

    private val gatewayRoot: String = Paths.normalize(rootPath)

    private var connectRequested: Boolean = false

    /**
     * MEGA's sequence number as a feed, except where the sequence number cannot speak.
     *
     * A pair rooted inside a mount gets no feed at all and scans, as it always did. That is a decision, not a limit of the
     * counter: `sc` does advance for changes made inside a share we hold, because those nodes and their action packets reach
     * this account like any other. What is thin is this adapter's in-share resolution, which real accounts have never
     * exercised (#47), and a page that answered "unchanged" for somebody else's folder would hide exactly the change no test
     * here can see. The condition comes off when that checklist has.
     */
    override val changeFeed: ChangeFeed? = if (MegaMounts.parse(gatewayRoot) != null) {
        null
    } else {
        MegaChangeFeed(gateway, accountId)
    }

    /**
     * MEGA's own CRC64 over a file's content, asked for one node at a time.
     *
     * It costs a lookup, not a download: the SDK keeps the fingerprint beside the size and modification time it already
     * reports. That is what makes `WITNESS` possible on MEGA at all, on a service that declares nothing else about what
     * it stores.
     */
    override val contentWitness: ContentWitness = object : ContentWitness {

        override val kind: ProviderDigestKind = ProviderDigestKind.CRC64

        override val contentDerived: Boolean = true

        override suspend fun digest(entry: FileEntry): ProviderDigest? {
            val fingerprint = session().fingerprint(gatewayPath(Paths.normalize(entry.path)))
            return fingerprint?.takeIf { it.isNotBlank() }
                ?.let { ProviderDigest(ProviderDigestKind.CRC64, it) }
        }
    }

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val start = gatewayPath(normalized)
        if (normalized.isNotEmpty()) {
            val self = session().node(start) ?: throw NotFoundException("not found: $path")
            if (!self.isDirectory) throw BackendException("not a directory: $path")
        }
        val out = mutableListOf<FileEntry>()
        collectChildren(start, out, mutableSetOf())
        return out
    }

    /**
     * The gateway, connected.
     *
     * [MegaGateway.connect] is "authenticate and fetch the node tree", and it is what a run pays for the whole tree: the
     * SWIG adapter logs in, calls `fetchNodes` and then answers everything from the SDK's in-memory copy. Asking for it
     * here rather than leaving it to the adapter's lazy check makes that cost the backend's own — visible in a counter, and
     * skipped entirely by a run the change feed can answer, which is the point of #122.
     */
    private suspend fun session(): MegaGateway {
        if (!connectRequested) {
            gateway.connect()
            connectRequested = true
        }
        return gateway
    }

    private suspend fun collectChildren(
        gatewayDirectory: String,
        out: MutableList<FileEntry>,
        visited: MutableSet<String>,
    ) {
        if (!visited.add(gatewayDirectory)) {
            throw BackendException("MEGA folder cycle at ${logicalPath(gatewayDirectory).ifEmpty { "/" }}")
        }
        for (child in session().children(gatewayDirectory)) {
            val logical = logicalPath(child.path)
            out.add(
                FileEntry(
                    path = logical,
                    isDirectory = child.isDirectory,
                    sizeBytes = if (child.isDirectory) null else child.sizeBytes,
                    modifiedAtEpochMillis = child.modifiedAtEpochMillis,
                    etag = null,
                ),
            )
            if (child.isDirectory) {
                collectChildren(child.path, out, visited)
            }
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val node = requireNode(path)
        return FileMetadata(
            sizeBytes = if (node.isDirectory) 0 else node.sizeBytes,
            modifiedAtEpochMillis = node.modifiedAtEpochMillis,
            etag = null,
            isDirectory = node.isDirectory,
        )
    }

    /**
     * MEGA's transfers, moved a buffer at a time.
     *
     * The SDK downloads into a file and uploads from one, so this is a disk passthrough rather than a socket stream: the
     * transfer itself is unchanged and what changes is who holds the bytes. A read serves them from the staged file as
     * they are asked for, and a sink fills one, so the heap holds a buffer instead of the file and the temporary
     * directory holds the file instead of the account's copy of it.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            val normalized = Paths.normalize(path)
            val node = requireNode(normalized)
            if (node.isDirectory) throw BackendException("not a file: $path")
            return session().openSource(gatewayPath(normalized))
                ?: throw BackendException("the MEGA gateway cannot stream $path")
        }

        override suspend fun openSink(path: String): ByteSink {
            refuseSharedWrite(path, "a write")
            val normalized = Paths.normalize(path)
            val parent = Paths.parent(normalized)
            if (parent.isNotEmpty()) {
                createDirectory(parent)
            }
            return session().openSink(gatewayPath(normalized))
                ?: throw BackendException("the MEGA gateway cannot stream a write to $path")
        }
    }

    override suspend fun read(path: String): ByteArray {
        val normalized = Paths.normalize(path)
        val node = requireNode(normalized)
        if (node.isDirectory) throw BackendException("not a file: $path")
        return session().download(gatewayPath(normalized))
    }

    override suspend fun write(path: String, content: ByteArray) {
        refuseSharedWrite(path, "a write")
        val normalized = Paths.normalize(path)
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        session().upload(gatewayPath(normalized), content)
    }

    override suspend fun createDirectory(path: String) {
        refuseSharedWrite(path, "creating a folder")
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        var current = ""
        for (segment in normalized.split('/')) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            val existing = session().node(gatewayPath(current))
            when {
                existing == null -> session().createFolder(gatewayPath(current))
                !existing.isDirectory -> throw BackendException("path component is a file: $segment")
            }
        }
    }

    /**
     * MEGA's removal takes the whole subtree, so the `recursive = false` case has to be refused
     * before the call rather than left to the service. A path that does not exist needs no guard:
     * deleting an absent path is a no-op, as it is for every backend.
     */
    override suspend fun delete(path: String, recursive: Boolean) {
        refuseSharedWrite(path, "a delete")
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the MEGA root")
        val target = gatewayPath(normalized)
        val node = session().node(target) ?: return
        if (node.isDirectory && !recursive && session().children(target).isNotEmpty()) {
            throw BackendException(
                "refusing to delete the non-empty directory $normalized without recursive",
            )
        }
        session().remove(target)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        refuseSharedWrite(sourcePath, "a move")
        refuseSharedWrite(targetPath, "a move")
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        if (source.isEmpty() || target.isEmpty()) {
            throw BackendException("cannot move the MEGA root")
        }
        if (source == target) return
        requireNode(source)
        val parent = Paths.parent(target)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        session().move(gatewayPath(source), gatewayPath(target))
    }

    /**
     * Anything under the reserved `in-shares/` namespace is somebody else's folder, so a mutation is
     * refused whatever level MEGA grants: writing there could rename or delete another account's
     * files, and creating a missing mount would build a same-named folder in our own drive instead of
     * failing. Reads stay open, which is what makes a shared folder usable as a source.
     */
    private fun refuseSharedWrite(path: String, action: String) {
        val mounted = MegaMounts.parse(gatewayPath(Paths.normalize(path))) ?: return
        throw BackendException(
            "$action is refused inside ${mounted.address}: that folder belongs to ${mounted.owner} and is " +
                "shared into this account. Shared folders are read-only here, so use it as the source of a " +
                "backup pair or copy what you need into your own drive; a two-way pair would have to delete " +
                "and rename the owner's files.",
        )
    }

    private suspend fun requireNode(path: String): MegaNode =
        session().node(gatewayPath(Paths.normalize(path)))
            ?: throw NotFoundException("not found: $path")

    private fun gatewayPath(logical: String): String = when {
        gatewayRoot.isEmpty() -> logical
        logical.isEmpty() -> gatewayRoot
        else -> "$gatewayRoot/$logical"
    }

    private fun logicalPath(gatewayPath: String): String =
        if (gatewayRoot.isEmpty()) gatewayPath else gatewayPath.removePrefix("$gatewayRoot/")
}
