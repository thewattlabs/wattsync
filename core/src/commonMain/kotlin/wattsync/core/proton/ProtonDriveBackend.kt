package wattsync.core.proton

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
import wattsync.core.proton.drive.ProtonDriveError

/**
 * The Proton Drive side of a pair, over [`ProtonDriveGateway`].
 *
 * Proton Drive has no path lookup: the SDK enumerates a folder's children and identifies each node by
 * a UID, so this class walks the tree one level at a time through the gateway. The walk and the rules
 * around it are this class's, not the adapter's, which is what lets `BackendConformance` measure them
 * without the SDK. The walk also happens once per run rather than on a timer, which keeps it inside
 * the vendor's rule against frequent recursive traversal.
 *
 * [rootPath] scopes the pair to a folder inside the account: every path the engine sees is relative
 * to it, and nothing outside it is listed, read or deleted. Without that, a pair pointed at
 * `/backup` would sync the user's whole drive.
 */
class ProtonDriveBackend(
    private val gateway: ProtonDriveGateway,
    private val rootPath: String = "",
) : Backend {

    private val gatewayRoot: String = Paths.normalize(rootPath)

    /**
     * What changed under this mount, from the gateway that owns the path index.
     *
     * An engine asks this after [connect], which is when a cursor first means anything: a feed answered before the tree
     * has been read once would have no way to place an event in a path.
     */
    override val changeFeed: ChangeFeed? get() = gateway.changeFeed

    /**
     * Proton's blocks, moved a buffer at a time in both directions.
     *
     * A block is at most 4 MiB of plaintext, and a streamed copy touches one at a time: a read decrypts a block when its
     * bytes are asked for and drops it afterwards, a write encrypts and sends one as it fills. What a caller keeps is
     * one buffer, not the file.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource = absentAsSpoken(path) { gateway.openSource(path) }

        override suspend fun openSink(path: String): ByteSink = absentAsSpoken(path) { gateway.openSink(path) }
    }

    /**
     * The gateway names an absent path its own way.
     *
     * The SPI has one name for it and the rest of this backend already answers with that one, so the two stream calls
     * translate rather than hand a caller an error no other method here raises.
     */
    private suspend fun <T> absentAsSpoken(path: String, block: suspend () -> T): T = try {
        block()
    } catch (absent: ProtonDriveError.NotFound) {
        throw NotFoundException("not found: $path", absent)
    }

    /**
     * The revision manifest as a witness: one metadata read per file, and no block transferred.
     *
     * It is the strongest cheap evidence in the tree after filen's, because the digests come from the uploader and are
     * signed. What it is not is a digest this app can recompute — Proton's manifest covers ciphertext blocks — so it is
     * recorded and compared as the provider's own statement, and the report says the comparison was not cross-checked.
     */
    override val contentWitness: ContentWitness = object : ContentWitness {

        override val kind: ProviderDigestKind = ProviderDigestKind.PROVIDER_MANIFEST

        override val contentDerived: Boolean = true

        override suspend fun digest(entry: FileEntry): ProviderDigest? =
            gateway.contentDigest(gatewayPath(Paths.normalize(entry.path)))
                ?.takeIf { it.isNotBlank() }
                ?.let { ProviderDigest(ProviderDigestKind.PROVIDER_MANIFEST, it) }
    }

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val start = gatewayPath(normalized)
        if (normalized.isNotEmpty()) {
            val self = gateway.node(start) ?: throw NotFoundException("not found: $path")
            if (!self.isDirectory) throw BackendException("not a directory: $path")
        }
        val out = mutableListOf<FileEntry>()
        collectChildren(start, out, mutableSetOf())
        return out
    }

    private suspend fun collectChildren(
        gatewayDirectory: String,
        out: MutableList<FileEntry>,
        visited: MutableSet<String>,
    ) {
        if (!visited.add(gatewayDirectory)) {
            throw BackendException("Proton Drive folder cycle at ${logicalPath(gatewayDirectory).ifEmpty { "/" }}")
        }
        for (child in gateway.children(gatewayDirectory)) {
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

    override suspend fun read(path: String): ByteArray {
        val normalized = Paths.normalize(path)
        val node = requireNode(normalized)
        if (node.isDirectory) throw BackendException("not a file: $path")
        return gateway.download(gatewayPath(normalized))
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        gateway.upload(gatewayPath(normalized), content)
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        var current = ""
        for (segment in normalized.split('/')) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            val existing = gateway.node(gatewayPath(current))
            when {
                existing == null -> gateway.createFolder(gatewayPath(current))
                !existing.isDirectory -> throw BackendException("path component is a file: $segment")
            }
        }
    }

    /**
     * Proton Drive's removal takes the whole subtree, so the `recursive = false` case has to be refused
     * before the call rather than left to the service. A path that does not exist needs no guard:
     * deleting an absent path is a no-op, as it is for every backend.
     */
    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the Proton Drive root")
        val target = gatewayPath(normalized)
        val node = gateway.node(target) ?: return
        if (node.isDirectory && !recursive && gateway.children(target).isNotEmpty()) {
            throw BackendException(
                "refusing to delete the non-empty directory $normalized without recursive",
            )
        }
        gateway.remove(target)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        if (source.isEmpty() || target.isEmpty()) {
            throw BackendException("cannot move the Proton Drive root")
        }
        if (source == target) return
        requireNode(source)
        val parent = Paths.parent(target)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        gateway.move(gatewayPath(source), gatewayPath(target))
    }

    private suspend fun requireNode(path: String): ProtonDriveNode =
        gateway.node(gatewayPath(Paths.normalize(path)))
            ?: throw NotFoundException("not found: $path")

    private fun gatewayPath(logical: String): String = when {
        gatewayRoot.isEmpty() -> logical
        logical.isEmpty() -> gatewayRoot
        else -> "$gatewayRoot/$logical"
    }

    private fun logicalPath(gatewayPath: String): String =
        if (gatewayRoot.isEmpty()) gatewayPath else gatewayPath.removePrefix("$gatewayRoot/")
}
