package wattsync.core.mega

/**
 * Resolves a `/`-separated path one name at a time, from a root node to a leaf.
 *
 * The SDK's own `MegaApi::getNodeByPath` documents that paths whose names contain `:` or `\` "aren't
 * compatible with this function", and MEGA allows both characters in a file name. Comparing the
 * names of the children a listing returns is the same comparison every other call makes, so a node
 * that appears in a listing also resolves — which is the rule the engines rely on, and what keeps a
 * file MEGA can hold from being reported as absent.
 *
 * [root] is expected to be present; an adapter that finds no root has lost the session and should
 * throw rather than answer "absent".
 */
object MegaPathWalk {

    fun <T> resolve(
        path: String,
        root: () -> T,
        children: (T) -> List<T>,
        name: (T) -> String,
        isDirectory: (T) -> Boolean,
    ): T? {
        var current = root()
        if (path.isEmpty()) return current
        for (segment in path.split('/')) {
            if (!isDirectory(current)) return null
            current = children(current).firstOrNull { name(it) == segment } ?: return null
        }
        return current
    }
}
