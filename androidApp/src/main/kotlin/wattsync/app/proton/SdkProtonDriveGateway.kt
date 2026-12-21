package wattsync.app.proton

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.firstOrNull
import me.proton.drive.sdk.ProtonDriveClient
import me.proton.drive.sdk.ProtonSdkClient
import me.proton.drive.sdk.entity.FileDownloaderRequest
import me.proton.drive.sdk.entity.FileNode
import me.proton.drive.sdk.entity.FileRevisionUploaderRequest
import me.proton.drive.sdk.entity.FileUploaderRequest
import me.proton.drive.sdk.entity.FolderNode
import me.proton.drive.sdk.entity.IdentifiedResult
import me.proton.drive.sdk.entity.Node
import me.proton.drive.sdk.entity.NodeMoveItem
import me.proton.drive.sdk.entity.NodeUid
import wattsync.core.paths.Paths
import wattsync.core.proton.ProtonDriveGateway
import wattsync.core.proton.ProtonDriveNode
import wattsync.core.proton.ProtonNodeEntry
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.proton.ProtonNodeSource
import wattsync.core.proton.ProtonPathResolver
import wattsync.core.spi.BackendException

/**
 * [ProtonDriveGateway] over the official SDK.
 *
 * Only translation lives here: the SDK owns the keys, the names and the wire, and [ProtonPathResolver] owns
 * everything about paths. This class connects, resolves names to uids, streams a file's bytes, and tells the
 * resolver what each write did to the tree — the four calls that keep its memory true without re-reading the
 * account.
 *
 * Every write goes through the path language [ProtonPathResolver] keeps, so a write is refused at the same
 * points a read is: an absent parent folder, a parent that is really a file, and a name the SDK could not
 * decrypt all fail here rather than becoming a node in the wrong place.
 *
 * A failed write is reported as a [BackendException] and the tree is left as the service has it, not as this
 * class hoped it would be: nothing is recorded on the resolver until the SDK has answered.
 */
class SdkProtonDriveGateway(
    private val factory: ProtonDriveClientFactory,
    private val scope: CoroutineScope,
) : ProtonDriveGateway {

    private val index = ProtonNodeIndex()
    private var client: ProtonDriveClient? = null
    private var resolver: ProtonPathResolver? = null

    override suspend fun connect() {
        val created = factory.create(scope)
        val root = created.getMyFilesFolder()
        client = created
        resolver = ProtonPathResolver(index, SdkProtonNodeSource(created))
            .also { it.root(root.uid.value, root.creationTime.toEpochMilli()) }
    }

    override suspend fun node(path: String): ProtonDriveNode? = requireResolver().resolve(path)

    override suspend fun children(path: String): List<ProtonDriveNode> = requireResolver().children(path)

    override suspend fun download(path: String): ByteArray {
        val client = requireClient()
        val node = requireResolver().require(path)
        if (node.isDirectory) throw BackendException("not a file: $path")
        val file = client.fileNode(node)
        val downloader = client.downloader(FileDownloaderRequest(revisionUid = file.activeRevision.uid))
        return downloader.use { open ->
            val sink = ByteArrayOutputStream(file.activeRevision.claimedSize?.toInt() ?: 0)
            val controller = open.downloadToStream(scope, Channels.newChannel(sink))
            try {
                controller.awaitCompletion()
            } finally {
                controller.close()
            }
            sink.toByteArray()
        }
    }

    override suspend fun upload(path: String, content: ByteArray) {
        val client = requireClient()
        val resolver = requireResolver()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the Proton Drive root")
        val parentPath = Paths.parent(normalized)
        val parent = resolver.require(parentPath)
        if (!parent.isDirectory) throw BackendException("not a directory: $parentPath")
        val existing = resolver.resolve(normalized)
        if (existing?.isDirectory == true) throw BackendException("not a file: $path")

        val uploader = if (existing == null) {
            client.uploader(
                FileUploaderRequest(
                    parentFolderUid = NodeUid(parent.uid),
                    name = Paths.name(normalized),
                    mediaType = MEDIA_TYPE,
                    fileSize = content.size.toLong(),
                    lastModificationTime = null,
                    overrideExistingDraftByOtherClient = true,
                ),
            )
        } else {
            client.uploader(
                FileRevisionUploaderRequest(
                    currentActiveRevisionUid = client.fileNode(existing).activeRevision.uid,
                    lastModificationTime = null,
                    size = content.size.toLong(),
                ),
            )
        }

        val written = uploader.use { open ->
            val controller = open.uploadFromStream(scope, Channels.newChannel(ByteArrayInputStream(content)))
            try {
                controller.awaitCompletion()
            } finally {
                controller.close()
            }
        }
        val node = client.getNode(written.nodeUid)
        resolver.recordCreated(
            ProtonDriveNode(
                path = normalized,
                isDirectory = false,
                sizeBytes = node?.let { sizeOf(it) } ?: content.size.toLong(),
                modifiedAtEpochMillis = node?.let { modifiedAtOf(it) },
                uid = written.nodeUid.value,
            ),
        )
    }

    override suspend fun createFolder(path: String) {
        val client = requireClient()
        val resolver = requireResolver()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        val parentPath = Paths.parent(normalized)
        val parent = resolver.require(parentPath)
        if (!parent.isDirectory) throw BackendException("not a directory: $parentPath")
        val created = client.createFolder(NodeUid(parent.uid), Paths.name(normalized))
        resolver.recordCreated(
            ProtonDriveNode(
                path = normalized,
                isDirectory = true,
                sizeBytes = 0,
                modifiedAtEpochMillis = created.creationTime.toEpochMilli(),
                uid = created.uid.value,
            ),
        )
    }

    override suspend fun remove(path: String) {
        val client = requireClient()
        val resolver = requireResolver()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot remove the Proton Drive root")
        val node = resolver.resolve(normalized) ?: return
        client.trashedOrThrow(listOf(NodeUid(node.uid)), "remove $path")
        resolver.recordRemoved(normalized)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val client = requireClient()
        val resolver = requireResolver()
        val target = Paths.normalize(targetPath)
        if (target.isEmpty()) throw BackendException("cannot move onto the Proton Drive root")
        val source = resolver.require(sourcePath)
        val sourceParentPath = Paths.parent(source.path)
        val sourceParent = resolver.require(sourceParentPath)
        val targetParentPath = Paths.parent(target)
        val targetParent = resolver.require(targetParentPath)
        if (!targetParent.isDirectory) throw BackendException("not a directory: $targetParentPath")

        val replaced = resolver.resolve(target)
        if (replaced != null && replaced.uid != source.uid) {
            client.trashedOrThrow(listOf(NodeUid(replaced.uid)), "replace $targetPath")
            resolver.recordRemoved(target)
        }

        val moved = client.moveNodes(
            listOf(
                NodeMoveItem(
                    nodeUid = NodeUid(source.uid),
                    currentParentUid = NodeUid(sourceParent.uid),
                    currentName = Paths.name(source.path),
                    targetName = Paths.name(target),
                ),
            ),
            NodeUid(targetParent.uid),
        ).firstOrNull()
            ?: throw BackendException("the SDK reported nothing for moving $sourcePath to $targetPath")
        when (moved) {
            is IdentifiedResult.Success<*, *> -> resolver.recordMoved(source.path, source.copy(path = target))
            is IdentifiedResult.Failure<*> -> throw BackendException(
                "Proton Drive refused to move $sourcePath to $targetPath: ${moved.error.message}",
                moved.error,
            )
        }
    }

    override suspend fun close() {
        client?.close()
        client = null
        resolver = null
        index.clear()
    }

    private fun requireClient(): ProtonDriveClient =
        client ?: throw BackendException("the Proton Drive gateway is not connected")

    private fun requireResolver(): ProtonPathResolver =
        resolver ?: throw BackendException("the Proton Drive gateway is not connected")

    private suspend fun ProtonDriveClient.fileNode(node: ProtonDriveNode): FileNode =
        getNode(NodeUid(node.uid)) as? FileNode
            ?: throw BackendException("the SDK did not answer ${node.uid} as a file")

    private suspend fun ProtonSdkClient.trashedOrThrow(uids: List<NodeUid>, operation: String) {
        val result = trashNodes(uids).firstOrNull()
            ?: throw BackendException("the SDK reported nothing for $operation")
        when (result) {
            is IdentifiedResult.Success<*, *> -> Unit
            is IdentifiedResult.Failure<*> -> throw BackendException(
                "Proton Drive refused to $operation: ${result.error.message}",
                result.error,
            )
        }
    }

    private companion object {
        /**
         * Proton stores this string with the node and uses it for its own previews; the bytes are ours, so a
         * wrong media type costs a thumbnail and never the content.
         */
        const val MEDIA_TYPE = "application/octet-stream"
    }
}

/**
 * The size Proton records for a node, as the file's own size.
 *
 * `activeRevision.claimedSize` is the length the uploading client said its content has — the number a local
 * filesystem would report — while `totalStorageSize` is what the account is charged for, which includes
 * encryption overhead. Comparing the two sides of a sync needs the first, and falls back to the second only
 * for a revision uploaded by a client that claimed nothing.
 */
private fun sizeOf(node: Node): Long =
    (node as? FileNode)?.let { it.activeRevision.claimedSize ?: it.totalStorageSize } ?: 0

/**
 * When the content last changed, as the uploading client claimed it.
 *
 * `claimedModificationTime` is the file's own modification time, carried through the upload so that a copy
 * made by this app keeps the time it had locally. A revision that claims nothing still has a creation time,
 * which is the closest thing the account knows.
 */
private fun modifiedAtOf(node: Node): Long =
    (node as? FileNode)?.activeRevision?.claimedModificationTime?.toInstant()?.toEpochMilli()
        ?: node.creationTime.toEpochMilli()

/** The one SDK call path resolution needs, with names and sizes read off each node. */
private class SdkProtonNodeSource(private val client: ProtonDriveClient) : ProtonNodeSource {

    override suspend fun children(folderUid: String): List<ProtonNodeEntry> {
        val entries = mutableListOf<ProtonNodeEntry>()
        client.enumerateFolderChildrenNodeUids(NodeUid(folderUid)).collect { uid ->
            val node = client.getNode(uid) ?: return@collect
            val name = node.name.getOrElse { failure ->
                throw BackendException(
                    "the name of Proton node ${node.uid.value} could not be decrypted: ${failure.message}",
                )
            }
            entries += ProtonNodeEntry(
                name = name,
                uid = node.uid.value,
                isDirectory = node is FolderNode,
                sizeBytes = sizeOf(node),
                modifiedAtEpochMillis = modifiedAtOf(node),
            )
        }
        return entries
    }
}
