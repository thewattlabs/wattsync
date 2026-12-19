package wattsync.core.browse

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.NotFoundException

data class BrowseFolder(
    val path: String,
    val name: String,
)

/**
 * Turns a backend's flat, recursive listing into one level of folders for the subfolder picker, so
 * every backend can be browsed through the same `Backend.list` the engines already rely on.
 */
object FolderBrowser {

    const val ROOT_LABEL = "/"

    suspend fun folders(backend: Backend, directory: String): List<BrowseFolder> {
        val normalized = Paths.normalize(directory)
        val entries = try {
            backend.list(normalized)
        } catch (e: NotFoundException) {
            return emptyList()
        }
        return entries
            .filter { it.isDirectory && Paths.parent(it.path) == normalized && Paths.name(it.path).isNotEmpty() }
            .map { BrowseFolder(it.path, Paths.name(it.path)) }
            .sortedBy { it.name.lowercase() }
    }
}
