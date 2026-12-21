package wattsync.core.proton

import wattsync.core.paths.Paths

/**
 * What one run knows about a Proton Drive tree: which path belongs to which node, and which nodes sit
 * under which folder.
 *
 * The SDK has no path lookup. It identifies a node by an opaque uid and reaches others by enumerating a
 * folder's children, so an adapter that speaks paths has to remember what it has already resolved. Walking
 * the tree again for every call would be the recursive traversal Proton's SDK documentation explicitly
 * forbids, and on a large account it would also be the slowest thing the app does.
 *
 * The index is deliberately dumb: it never fetches anything itself and never decides whether a path is
 * allowed. Everything that can be got wrong about paths — the pair's root, recursion, "absent" versus
 * "unreadable" — stays in [ProtonDriveBackend], which is measured by `BackendConformance`. What lives here
 * is the bookkeeping an SDK-backed gateway needs, and nothing else.
 */
class ProtonNodeIndex {

    private val byPath = mutableMapOf<String, ProtonDriveNode>()
    private val byUid = mutableMapOf<String, ProtonDriveNode>()

    val size: Int get() = byPath.size

    fun clear() {
        byPath.clear()
        byUid.clear()
    }

    /**
     * Records a node under its normalized path. A node whose path changed replaces the old entry, because a
     * move that kept the stale path would make the next lookup answer with a uid the tree no longer has.
     */
    fun put(node: ProtonDriveNode) {
        val normalized = node.copy(path = Paths.normalize(node.path))
        byUid[normalized.uid]?.let { previous ->
            if (previous.path != normalized.path) byPath.remove(previous.path)
        }
        byPath.remove(normalized.path)?.let { previous ->
            if (previous.uid != normalized.uid) byUid.remove(previous.uid)
        }
        byPath[normalized.path] = normalized
        byUid[normalized.uid] = normalized
    }

    fun node(path: String): ProtonDriveNode? = byPath[Paths.normalize(path)]

    fun nodeByUid(uid: String): ProtonDriveNode? = byUid[uid]

    /** The recorded direct children of [path], by path, so callers see a stable order. */
    fun children(path: String): List<ProtonDriveNode> {
        val parent = Paths.normalize(path)
        return byPath.values
            .filter { it.path.isNotEmpty() && Paths.parent(it.path) == parent }
            .sortedBy { it.path }
    }

    fun remove(path: String): ProtonDriveNode? {
        val gone = byPath.remove(Paths.normalize(path)) ?: return null
        byUid.remove(gone.uid)
        return gone
    }

    /**
     * Drops [path] and everything recorded below it, returning everything it dropped.
     *
     * Proton removes a whole subtree, and a descendant that outlived it would answer a later lookup with a
     * uid the tree no longer has — an absent path that reads as present, which is exactly the confusion this
     * index exists to prevent. What was dropped is returned because a caller that has to forget more than
     * paths — the resolver un-marking the folders it had enumerated — would otherwise have to guess which
     * uids were involved after the evidence is gone.
     */
    fun removeSubtree(path: String): List<ProtonDriveNode> {
        val normalized = Paths.normalize(path)
        val dropped = mutableListOf<ProtonDriveNode>()
        remove(normalized)?.let { dropped += it }
        val prefix = if (normalized.isEmpty()) "" else "$normalized/"
        byPath.keys.filter { it.startsWith(prefix) }.toList().forEach { descendant ->
            byPath.remove(descendant)?.let { gone ->
                byUid.remove(gone.uid)
                dropped += gone
            }
        }
        return dropped
    }
}
