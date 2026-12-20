package wattsync.core.spi

import wattsync.core.paths.Paths

const val DEFAULT_SEARCH_RESULTS = 100

/**
 * The direct children of [path], directories first, then by path.
 *
 * A browser shows one folder at a time, but [Backend.list] is recursive by contract — it answers
 * with the whole subtree. The depth filter therefore belongs here, once, instead of in every
 * caller and every backend; walking the result and calling `list` again for each directory would
 * list the same files once per level.
 *
 * [NotFoundException] from a folder that does not exist is propagated, not turned into an empty
 * list: "this folder is gone" and "this folder is empty" are different answers.
 */
suspend fun Backend.listChildren(path: String): List<FileEntry> {
    val normalized = Paths.normalize(path)
    val prefix = if (normalized.isEmpty()) "" else "$normalized/"
    return list(normalized)
        .filter { entry ->
            val rest = entry.path.removePrefix(prefix)
            rest.isNotEmpty() && !rest.contains('/')
        }
        .sortedWith(compareBy({ !it.isDirectory }, { it.path }))
}

/**
 * Every entry whose path contains [query], case-insensitively, directories first.
 *
 * One listing for the whole tree, because [Backend.list] already returns the whole tree: the
 * previous implementation walked it and listed every directory again.
 *
 * A query that matches a directory also matches what is inside it, which is what a user searching
 * for a folder name expects. A failed listing throws — a search that cannot see part of the tree
 * must not answer "no matches".
 */
suspend fun Backend.search(
    query: String,
    maxResults: Int = DEFAULT_SEARCH_RESULTS,
): List<FileEntry> {
    if (query.isBlank()) return emptyList()
    val needle = query.lowercase()
    return list("")
        .filter { it.path.lowercase().contains(needle) }
        .sortedWith(compareBy({ !it.isDirectory }, { it.path }))
        .take(maxResults)
}
