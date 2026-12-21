package wattsync.core.spi

data class FileEntry(
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
    val etag: String?,
)

data class FileMetadata(
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
    val etag: String?,
    val isDirectory: Boolean,
)

open class BackendException(message: String, cause: Throwable? = null) : Exception(message, cause)

class NotFoundException(message: String, cause: Throwable? = null) : BackendException(message, cause)

class ValidationException(message: String) : BackendException(message)

/**
 * A path-addressed view of one storage side.
 *
 * The contract below is what the sync engines and the vault layer rely on; `BackendConformance` in
 * `commonTest` asserts it so a new backend cannot ship with a different interpretation. A backend
 * that cannot honour one of these must not be selectable from the app.
 *
 * - Paths are relative to the backend's own root, `/`-separated, and never start with `/`.
 * - **`list` is recursive**: it returns every descendant of [path], directories included, not only
 *   the direct children. The engines call it once for the root and expect the whole tree.
 * - A path that is **absent** is reported as [NotFoundException], never as an empty listing, `null`
 *   or `false`: "absent" and "could not be read" are different answers and the engines act on them
 *   differently. A failed listing throws; it never returns a shorter list.
 * - **`write` replaces**: writing a path that already holds a file leaves one file with the new content, never a
 *   second entry beside it, and never a renamed or parked leftover. `BackendConformance` asserts it, because a
 *   backend that adds a duplicate makes every later scan see two files with one path.
 * - `delete` of an absent path is a no-op (the engines use it to clean up after a failed write);
 *   deleting a non-empty directory with `recursive = false` throws [BackendException].
 *
 * [changeFeed] is the one part a backend may decline: a service that can say what changed since a cursor is
 * cheaper to synchronise from than a tree walk, and one that cannot is scanned. Declining is not the same as
 * silently having none — `BackendCoverageRegistry` requires every backend here to name either its feed or
 * the reason it has none, so the engines' fallback path is a decision rather than an oversight.
 */
interface Backend {

    /**
     * The feed of changes under this backend's root, or `null` when the service cannot say.
     *
     * A default rather than an abstract member: `VaultBackend` and a plain directory have nothing better
     * than a scan, and making this mandatory would force them to invent a feed that is a listing wearing a
     * cursor.
     */
    val changeFeed: ChangeFeed? get() = null
    /** Every descendant of [path]; throws [NotFoundException] if it does not exist. */
    suspend fun list(path: String): List<FileEntry>

    /** Throws [NotFoundException] if [path] does not exist. */
    suspend fun metadata(path: String): FileMetadata

    suspend fun read(path: String): ByteArray

    suspend fun write(path: String, content: ByteArray)

    suspend fun delete(path: String, recursive: Boolean)

    suspend fun move(sourcePath: String, targetPath: String)

    suspend fun createDirectory(path: String)
}

suspend fun Backend.exists(path: String): Boolean = try {
    metadata(path)
    true
} catch (e: NotFoundException) {
    false
}

suspend fun Backend.metadataOrNull(path: String): FileMetadata? = try {
    metadata(path)
} catch (e: NotFoundException) {
    null
}

suspend fun Backend.writeReplacing(path: String, content: ByteArray, stagingSuffix: String = STAGING_SUFFIX) {
    val staged = stagedPath(path, stagingSuffix)
    write(staged, content)
    try {
        move(staged, path)
    } catch (e: Exception) {
        try {
            delete(staged, recursive = false)
        } catch (cleanupFailure: Exception) {
            e.addSuppressed(cleanupFailure)
        }
        throw e
    }
}

suspend fun Backend.moveParkingExisting(sourcePath: String, targetPath: String) {
    if (sourcePath == targetPath) return
    val parked = stagedPath(targetPath, PARKED_SUFFIX)
    val hadTarget = metadataOrNull(targetPath) != null
    if (hadTarget) {
        move(targetPath, parked)
    }
    try {
        move(sourcePath, targetPath)
    } catch (e: Exception) {
        if (hadTarget) {
            try {
                move(parked, targetPath)
            } catch (restoreFailure: Exception) {
                e.addSuppressed(restoreFailure)
            }
        }
        throw e
    }
    if (hadTarget) {
        try {
            delete(parked, recursive = true)
        } catch (_: Exception) {
        }
    }
}

fun stagedPath(path: String, stagingSuffix: String = STAGING_SUFFIX): String {
    val normalized = wattsync.core.paths.Paths.normalize(path)
    val parent = wattsync.core.paths.Paths.parent(normalized)
    val name = wattsync.core.paths.Paths.name(normalized)
    val stagedName = "$name$stagingSuffix"
    return if (parent.isEmpty()) stagedName else "$parent/$stagedName"
}

const val STAGING_SUFFIX = ".wattsync-staged"
const val PARKED_SUFFIX = ".wattsync-parked"
