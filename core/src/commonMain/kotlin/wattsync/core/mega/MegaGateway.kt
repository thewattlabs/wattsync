package wattsync.core.mega

import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * One node in a MEGA account, addressed by its full path from the account root.
 *
 * [path] is `/`-separated and never starts with `/`, matching the `Backend` contract, so an adapter
 * can hand the SDK's node tree through without inventing a second path language.
 */
data class MegaNode(
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
)

/**
 * Builds a [MegaNode] from the values MEGA reports for one node.
 *
 * `MegaNode::getModificationTime` is documented as **seconds** since the epoch and as valid only for
 * files (`megaapi.h`, "only valid for nodes of type TYPE_FILE"), while [MegaNode.modifiedAtEpochMillis]
 * and the `Backend` contract are milliseconds. The conversion lives here so an adapter cannot get the
 * unit wrong in one place and right in another, and a value MEGA did not report becomes `null` rather
 * than the epoch.
 */
fun megaNode(
    path: String,
    isDirectory: Boolean,
    sizeBytes: Long,
    modificationTimeSeconds: Long,
): MegaNode = MegaNode(
    path = path,
    isDirectory = isDirectory,
    sizeBytes = if (isDirectory) 0 else sizeBytes,
    modifiedAtEpochMillis = if (isDirectory || modificationTimeSeconds <= 0) {
        null
    } else {
        modificationTimeSeconds * 1000
    },
)

/**
 * The MEGA operations [`MegaBackend`] depends on.
 *
 * The split is deliberate: everything that can be got wrong about *paths* — recursion, the root the
 * pair points at, refusals, "absent" versus "unreadable" — lives in [`MegaBackend`] and is measured
 * by `BackendConformance` against an in-memory gateway. The SWIG-backed implementation of this
 * interface is the only part that needs the SDK, the native library and a real account, and it does
 * nothing but translate.
 *
 * An absent path is `null` from [node] and an empty list from [children]. A path that exists but
 * cannot be read throws: the same distinction every other backend is measured on, which is what the
 * conformance suite's denied-listing case asserts.
 */
interface MegaGateway {

    /** Authenticates and fetches the node tree; throws on any failure. */
    suspend fun connect()

    /** The node at [path], or `null` when there is none. The root is a directory at `""`. */
    suspend fun node(path: String): MegaNode?

    /** The direct children of the directory at [path]; empty when it has none. */
    suspend fun children(path: String): List<MegaNode>

    suspend fun download(path: String): ByteArray

    /**
     * The file at [path], a buffer at a time, or `null` when this gateway cannot stage one.
     *
     * MEGA's SDK writes a download into a file rather than into a socket, so a stream here is a *disk* passthrough: the
     * transfer still fills a temporary file and the bytes are handed over from it, one buffer at a time. The heap holds
     * one buffer rather than the file, which is what the registry entry claims; what it costs is free temporary space
     * the size of the file, and `SPECS` §7 says so where a pair is described.
     *
     * Declining is the honest answer for a gateway that has nowhere to stage, and the engines fall back to [download].
     */
    suspend fun openSource(path: String): ByteSource? = null

    suspend fun upload(path: String, content: ByteArray)

    /**
     * The file at [path] as something the caller writes a buffer at a time, or `null` when this gateway cannot stage one.
     *
     * The mirror of [openSource]: the caller's bytes go into a temporary file as they arrive, and closing the sink is
     * what uploads it — so a write holds a buffer, and a write that fails or is abandoned deletes the staged file and
     * puts nothing in the account. `SPECS` §7's note about the temporary space applies here too.
     */
    suspend fun openSink(path: String): ByteSink? = null

    suspend fun createFolder(path: String)

    /** Removes [path] and everything below it. MEGA keeps it in the rubbish bin. */
    suspend fun remove(path: String)

    /** Moves [sourcePath] to [targetPath], replacing whatever is there. */
    suspend fun move(sourcePath: String, targetPath: String)

    /**
     * MEGA's own `sc` sequence number: the account-wide counter its clients use to ask "did anything change?".
     *
     * It is the one thing a client can ask without fetching the tree, which is why the change feed is built on it. What
     * it covers is the account's own node tree — [MegaBackend]'s feed says so where the numbers are used, and the short
     * version is that it cannot speak for a folder another account shares in, because those are nodes in somebody else's
     * tree.
     *
     * `null` is the third answer, and it means "MEGA reported no counter this run can compare": the SDK returns nothing
     * usable when it has no account state to describe. That is not an error and must not be reported as one — a feed that
     * answered *it* with "nothing changed" would be exactly the silent bug this contract exists to prevent, and throwing
     * would make every run log a refusal it cannot act on. [MegaChangeFeed] answers it with an incomplete page, which is
     * the run's existing scan.
     */
    suspend fun sequenceNumber(): Long?

    /**
     * The fingerprint MEGA keeps for the file at [path], or `null` for a folder and for a path it has none for.
     *
     * MEGA computes a CRC64 over a file's content and reports it per node, so asking for it costs one lookup rather
     * than a download. It is a checksum, not a cryptographic digest: it detects damage, and `SPECS.md` §13 says what
     * that leaves out. It is on the gateway rather than reached through the SDK directly because the gateway is what
     * `MegaBackendConformanceTest` measures, and a capability only the real transport has is one nothing tests.
     */
    suspend fun fingerprint(path: String): String?

    suspend fun close()
}
