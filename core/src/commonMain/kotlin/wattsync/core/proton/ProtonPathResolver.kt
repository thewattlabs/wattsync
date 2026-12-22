package wattsync.core.proton

import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException

/**
 * A key could not be read in a way that makes the tree unsafe to list.
 *
 * Distinct from [ProtonKeyException] only in where it happened — the error names the node, because a caller has to be
 * able to say which link could not be read — and it extends [BackendException] so a sync run treats it as the backend
 * failure it is.
 */
class ProtonDriveSourceException(message: String, cause: Throwable? = null) :
    BackendException(message, cause)

/** One child of a Proton Drive folder, as the SDK names it: a name, and an opaque uid. */
class ProtonNodeEntry(
    val name: String,
    val uid: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
)

/**
 * The one SDK call path resolution needs: a folder's children.
 *
 * Kept as an interface so the walking can be measured without the SDK, a native library or an account — it
 * is the part where "absent" and "unreadable" get confused, and that distinction is what every backend here
 * is measured on.
 */
fun interface ProtonNodeSource {
    /** The direct children of the folder [folderUid]; throws when the folder cannot be read. */
    suspend fun children(folderUid: String): List<ProtonNodeEntry>
}

/**
 * Turns the SDK's uid-addressed tree into the path language [ProtonDriveBackend] speaks.
 *
 * One enumeration per folder, remembered in [index]: a lookup that has been done is not repeated, which is
 * both what Proton asks for (no recursive traversal) and the only sane way to walk a large account. What the
 * gateway changes afterwards is recorded through [recordCreated], [recordRemoved] and [recordMoved], so the
 * memory stays true to the tree without asking the service again — the one exception being a folder that
 * moved, whose children have to be read at their new parent after all. The index is per run; nothing here
 * survives a session, because a stale path would point at a uid the tree no longer has.
 *
 * The distinctions this class exists to keep:
 *
 * - A path that does not exist resolves to `null`. It is not an empty listing.
 * - A folder that cannot be read throws. A sync engine that treated a failed listing as "empty" would delete
 *   everything on the other side, which is the failure every backend in this tree must fail closed against.
 * - A node whose name cannot be decrypted throws rather than being skipped: a skipped node looks exactly
 *   like a deleted one.
 */
class ProtonPathResolver(
    private val index: ProtonNodeIndex,
    private val source: ProtonNodeSource,
) {
    private val loaded = mutableSetOf<String>()
    /** Records the root the account's tree hangs from; `""` is that root. */
    fun root(uid: String, modifiedAtEpochMillis: Long? = null): ProtonDriveNode {
        val node = ProtonDriveNode(
            path = "",
            isDirectory = true,
            sizeBytes = 0,
            modifiedAtEpochMillis = modifiedAtEpochMillis,
            uid = uid,
        )
        index.clear()
        loaded.clear()
        index.put(node)
        return node
    }

    suspend fun resolve(path: String): ProtonDriveNode? {
        val normalized = Paths.normalize(path)
        index.node(normalized)?.let { return it }
        var current = index.node("") ?: throw BackendException("the Proton Drive root is not loaded")
        if (normalized.isEmpty()) return current

        var walked = ""
        for (segment in normalized.split('/')) {
            if (!current.isDirectory) return null
            walked = Paths.join(walked, segment)
            current = index.node(walked) ?: run {
                load(current)
                index.node(walked) ?: return null
            }
        }
        return current
    }

    suspend fun children(path: String): List<ProtonDriveNode> {
        val folder = resolve(path)
            ?: throw NotFoundException("not found: $path")
        if (!folder.isDirectory) throw BackendException("not a directory: $path")
        load(folder)
        return index.children(folder.path)
    }

    suspend fun require(path: String): ProtonDriveNode =
        resolve(path) ?: throw NotFoundException("not found: $path")

    /**
     * Records a node the gateway has just created, so the next lookup answers with it instead of asking the
     * service to enumerate the folder again.
     */
    fun recordCreated(node: ProtonDriveNode) {
        index.put(node)
    }

    /**
     * Records that [path] and everything below it left the tree.
     *
     * A trashed node keeps its uid, so its entries are dropped rather than kept as unreachable ones: a path
     * that resolves to a node the account no longer lists is worse than a path that does not resolve.
     */
    fun recordRemoved(path: String) {
        index.removeSubtree(path)
    }

    /**
     * Records that [node] now lives at its own path, having come from [sourcePath].
     *
     * A moved directory drags everything below it with it, and every folder in that subtree was read at a
     * path that no longer exists. Their entries go, and so does their record of having been enumerated: a
     * remembered enumeration would answer the folder at its new path with the entries it had at the old one,
     * and the children would never be read where they actually are.
     */
    fun recordMoved(sourcePath: String, node: ProtonDriveNode) {
        val dropped = index.removeSubtree(sourcePath)
        index.put(node)
        dropped.filter { it.isDirectory }.forEach { loaded -= it.uid }
        if (node.isDirectory) loaded -= node.uid
    }

    /**
     * Enumerates [folder] once. The set is what makes an empty folder cheap to ask about again without asking
     * the service again — and what keeps a listing that failed from being mistaken for one that succeeded.
     */
    private suspend fun load(folder: ProtonDriveNode) {
        if (folder.uid in loaded) return
        // Marked only after the listing succeeded, so a failed enumeration is retried rather than
        // remembered as an empty folder.
        val entries = source.children(folder.uid)
        loaded += folder.uid
        entries.forEach { entry ->
            index.put(
                ProtonDriveNode(
                    path = Paths.join(folder.path, entry.name),
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                    modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
                    uid = entry.uid,
                ),
            )
        }
    }
}
