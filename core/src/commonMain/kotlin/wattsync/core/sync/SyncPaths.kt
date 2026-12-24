package wattsync.core.sync

import wattsync.core.paths.Paths
import wattsync.core.spi.PARKED_SUFFIX
import wattsync.core.spi.STAGING_SUFFIX

object SyncPaths {
    const val TEMP_PREFIX = ".wattsync-tmp-"
    const val VERSIONS_DIR = ".wattsync-versions"

    fun tempPath(path: String): String {
        val normalized = Paths.normalize(path)
        return Paths.join(Paths.parent(normalized), TEMP_PREFIX + Paths.name(normalized))
    }

    /**
     * Whether [path] is one of the names this app reserves for its own scratch work.
     *
     * Both shapes of the temporary marker count: the `.wattsync-tmp-` prefix the engines write a copy
     * under, and the same marker as a suffix on the file it belongs to — `report.txt.wattsync-tmp-<random>`,
     * which is the sibling an SFTP upload stages into — because a leftover is this app's own work and
     * must never be read as a file the user has.
     */
    fun isSystemPath(path: String): Boolean {
        val normalized = try {
            Paths.normalize(path)
        } catch (e: IllegalArgumentException) {
            return false
        }
        val name = Paths.name(normalized)
        if (name.contains(TEMP_PREFIX)) return true
        if (name.endsWith(STAGING_SUFFIX) || name.endsWith(PARKED_SUFFIX)) return true
        return normalized == VERSIONS_DIR || normalized.startsWith("$VERSIONS_DIR/")
    }
}
