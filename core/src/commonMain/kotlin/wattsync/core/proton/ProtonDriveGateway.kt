package wattsync.core.proton

import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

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

    /**
     * A comparable statement over the digests the current revision of [path] declares, or `null` when the path is a
     * folder, has no revision, or [path] is not there.
     *
     * The value is the revision's per-block digests, in index order, joined — Proton signs that set, and the signature is
     * verified before this method answers, so two equal strings mean the same blocks under the same signature. It is
     * returned as one opaque string rather than as a digest of our own because nothing here may pretend to recompute
     * Proton's statement: the record stores it whole, and a change in it is what a check reports.
     *
     * A revision whose manifest this client cannot verify throws, as a download does: `SPECS.md` §13 lists the three
     * cases, and a witness that answered anyway would be reporting on blocks nobody had vouched for.
     */
    suspend fun contentDigest(path: String): String?

    suspend fun upload(path: String, content: ByteArray)

    suspend fun createFolder(path: String)

    /** Removes [path] and everything below it. Proton Drive keeps it in the trash. */
    suspend fun remove(path: String)

    /** Moves [sourcePath] to [targetPath], replacing whatever is there. */
    suspend fun move(sourcePath: String, targetPath: String)

    /**
     * What changed under this mount, or `null` when the gateway cannot say — which is also its answer before [connect],
     * because a cursor belongs to a session that has read the tree once.
     *
     * It is a member here rather than only on `ProtonDriveBackend` because the feed needs the same path index the
     * resolver built: answering from somewhere with its own idea of the tree would be a second source of paths, which is
     * how a deletion ends up applied to the wrong file.
     */
    val changeFeed: ChangeFeed? get() = null

    suspend fun close()

    /**
     * The file at [path], a block at a time.
     *
     * A gateway that answers this keeps a copy off this process's heap: every check a whole-file read makes is still
     * made, in the same order relative to each block, but only one block is held at a time.
     */
    suspend fun openSource(path: String): ByteSource

    /**
     * The file at [path] as [write] would leave it, for a caller whose bytes arrive a buffer at a time.
     *
     * The same commit [write] makes, reached a block at a time; abandoning the sink commits nothing.
     */
    suspend fun openSink(path: String): ByteSink
}
