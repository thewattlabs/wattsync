package wattsync.core.proton

/**
 * One node in a Proton Drive account.
 *
 * [path] is ours, not the service's: Proton identifies a node by an opaque [uid] and by a name it
 * lets people change, so an adapter resolves a path by walking names and hands the result back with
 * both. Keeping the path language here means `ProtonDriveBackend` never has to know what a UID is,
 * and the adapter never has to know what a sync rule is.
 */
data class ProtonDriveNode(
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
    val uid: String,
)

/**
 * The Proton Drive operations [ProtonDriveBackend] depends on.
 *
 * The split is the same one `MegaBackend` uses, for the same reason: everything that can be got wrong
 * about *paths* — recursion, the root the pair points at, refusals, "absent" versus "unreadable" —
 * lives in [ProtonDriveBackend] and is measured by `BackendConformance` against an in-memory gateway.
 * The SDK-backed implementation is the only part that needs the Proton Drive SDK, its native
 * libraries and an account, and it does nothing but translate.
 *
 * An absent path is `null` from [node] and an empty list from [children]. A path that exists but
 * cannot be read throws: the same distinction every other backend is measured on, which is what the
 * conformance suite's denied-listing case asserts.
 */
interface ProtonDriveGateway {

    /** Opens an authenticated client for the account the pair belongs to; throws on any failure. */
    suspend fun connect()

    /** The node at [path], or `null` when there is none. The root is a directory at `""`. */
    suspend fun node(path: String): ProtonDriveNode?

    /** The direct children of the directory at [path]; empty when it has none. */
    suspend fun children(path: String): List<ProtonDriveNode>

    suspend fun download(path: String): ByteArray

    suspend fun upload(path: String, content: ByteArray)

    suspend fun createFolder(path: String)

    /** Removes [path] and everything below it. Proton Drive keeps it in the trash. */
    suspend fun remove(path: String)

    /** Moves [sourcePath] to [targetPath], replacing whatever is there. */
    suspend fun move(sourcePath: String, targetPath: String)

    suspend fun close()
}
