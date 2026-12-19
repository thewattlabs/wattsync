package wattsync.core.sync

import wattsync.core.paths.Paths

object SyncPaths {
    const val TEMP_DIR = ".wattsync-tmp"
    const val VERSIONS_DIR = ".wattsync-versions"

    fun isSystemPath(path: String): Boolean {
        val normalized = try {
            Paths.normalize(path)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return normalized == TEMP_DIR || normalized.startsWith("$TEMP_DIR/") ||
            normalized == VERSIONS_DIR || normalized.startsWith("$VERSIONS_DIR/")
    }
}
