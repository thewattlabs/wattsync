package wattsync.core.proton.drive

import wattsync.core.proton.ProtonDriveGateway
import wattsync.core.proton.ProtonDriveNode
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.proton.ProtonPathResolver
import wattsync.core.spi.BackendException
import wattsync.core.spi.ChangeFeed

/**
 * [ProtonDriveGateway] over our own transport and keyring: the SDK's replacement on the read side.
 *
 * Everything that is not the service itself comes from code that already had tests: the path rules, the absent-versus-
 * empty distinction and the node cache are [ProtonPathResolver]'s and [ProtonNodeIndex]'s, unchanged; the names and keys
 * are [ProtonDriveSource]'s; the bodies are [ProtonDriveTransport]'s. What this class adds is the join and the connection
 * state — so a change here cannot quietly move a path rule.
 *
 * Three shapes of state are deliberate. The signer is a [ProtonKeyHandle], not key material, so nothing here can leak
 * the address key. A connection that fails leaves [connected] `false` and nothing half-open. And the writes refuse with
 * [ProtonDriveError.Unsupported] naming the operation rather than failing later inside a call that looked like it worked:
 * the upload path needs block encryption and the revision/trash semantics, which is #117's remaining work and #114's
 * block crypto, and a silent no-op would be worse than a refusal.
 */
class DriveProtonDriveGateway(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val signer: ProtonKeyHandle,
    private val shareId: String,
    private val rootLinkId: String,
    private val pageSize: Int = ProtonDriveTransport.DEFAULT_PAGE_SIZE,
) : ProtonDriveGateway {

    private var resolver: ProtonPathResolver? = null
    private var events: ChangeFeed? = null

    /** Whether [connect] has completed, which is also what every call below requires. */
    val connected: Boolean get() = resolver != null

    /**
     * The volume's event log, over the same source and the same path index [connect] built.
     *
     * Sharing the index is the whole point: an event carries a link id, and the only thing that can turn one into a path
     * the engines recognise is the index the resolver is filling as it walks. A feed with an index of its own would
     * answer paths nothing else agrees with.
     */
    override val changeFeed: ChangeFeed? get() = events

    override suspend fun connect() {
        val opened = ProtonDriveSource(transport, keyring, signer, shareId, rootLinkId, pageSize)
        val root = opened.open()
        val index = ProtonNodeIndex()
        val paths = ProtonPathResolver(index, opened)
        paths.root(root)
        resolver = paths
        events = ProtonDriveFeed(transport, opened, index, volumeId = opened.volumeId)
    }

    override suspend fun node(path: String): ProtonDriveNode? = resolver().resolve(path)

    override suspend fun children(path: String): List<ProtonDriveNode> = resolver().children(path)

    override suspend fun download(path: String): ByteArray = unsupported("download", path)

    override suspend fun upload(path: String, content: ByteArray) = unsupported("upload", path)

    override suspend fun createFolder(path: String) = unsupported("createFolder", path)

    override suspend fun remove(path: String) = unsupported("remove", path)

    override suspend fun move(sourcePath: String, targetPath: String) =
        unsupported("move", "$sourcePath -> $targetPath")

    override suspend fun close() {
        resolver = null
        events = null
    }

    private fun resolver(): ProtonPathResolver =
        resolver ?: throw BackendException("the Proton Drive gateway is not connected")

    private fun unsupported(operation: String, path: String): Nothing =
        throw ProtonDriveError.Unsupported(
            operation,
            "$operation of $path is not implemented yet: it needs the write path's block encryption and its " +
                "revision/trash rules, which is the rest of #117",
        )
}
