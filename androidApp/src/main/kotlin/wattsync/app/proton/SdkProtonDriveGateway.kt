package wattsync.app.proton

import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import me.proton.drive.sdk.ProtonDriveClient
import me.proton.drive.sdk.entity.FileDownloaderRequest
import me.proton.drive.sdk.entity.FileNode
import me.proton.drive.sdk.entity.FolderNode
import me.proton.drive.sdk.entity.NodeUid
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
 * everything about paths. This class connects, resolves names to uids, and streams a file's bytes.
 *
 * **It is read-only for now.** `upload`, `createFolder`, `remove` and `move` are the remaining half of
 * #103 and throw rather than pretend: a write path that has never been exercised against the service is
 * worse than an absent one, and nothing constructs this gateway yet — `ProtonDriveBackend` is measured
 * against `FakeProtonDriveGateway`.
 *
 * A node whose name cannot be decrypted is an error, not a skipped entry: a skipped node is
 * indistinguishable from a deleted one to the sync engine.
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
        val file = client.getNode(NodeUid(node.uid)) as? FileNode
            ?: throw BackendException("the SDK did not answer ${node.uid} as a file")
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

    override suspend fun upload(path: String, content: ByteArray) = notYet("upload")

    override suspend fun createFolder(path: String) = notYet("createFolder")

    override suspend fun remove(path: String) = notYet("remove")

    override suspend fun move(sourcePath: String, targetPath: String) = notYet("move")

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

    private fun notYet(operation: String): Nothing = throw BackendException(
        "Proton Drive $operation is not implemented yet: the gateway is read-only until the write path " +
            "lands with #103's replay harness",
    )
}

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
                sizeBytes = (node as? FileNode)?.totalStorageSize ?: 0,
                modifiedAtEpochMillis = node.creationTime.toEpochMilli(),
            )
        }
        return entries
    }
}
