package wattsync.core.proton.drive

import wattsync.core.proton.ProtonDriveGateway
import wattsync.core.proton.ProtonDriveNode
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.proton.ProtonPathResolver
import wattsync.core.spi.BackendException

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

    /** Whether [connect] has completed, which is also what every call below requires. */
    val connected: Boolean get() = resolver != null

    override suspend fun connect() {
        val opened = ProtonDriveSource(transport, keyring, signer, shareId, rootLinkId, pageSize)
        val root = opened.open()
        val paths = ProtonPathResolver(ProtonNodeIndex(), opened)
        paths.root(root)
        resolver = paths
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
