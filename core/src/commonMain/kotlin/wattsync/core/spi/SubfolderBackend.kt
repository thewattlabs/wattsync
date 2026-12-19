package wattsync.core.spi

import wattsync.core.hash.Hasher
import wattsync.core.paths.Paths

class SubfolderBackend(private val inner: Backend, private val subfolder: String) : Backend {

    private val prefix: String = Paths.normalize(subfolder)

    init {
        require(prefix.isNotEmpty()) { "subfolder must not be empty" }
        require(!prefix.contains("..")) { "subfolder must not contain '..'" }
    }

    override suspend fun list(path: String): List<FileEntry> {
        val resolved = resolve(path)
        return inner.list(resolved).map { entry ->
            val rel = relativize(entry.path)
                ?: throw BackendException(
                    "backend listed '${entry.path}', which is outside the configured subfolder '$prefix'",
                )
            entry.copy(path = rel)
        }
    }

    override suspend fun metadata(path: String): FileMetadata = inner.metadata(resolve(path))

    override suspend fun read(path: String): ByteArray = inner.read(resolve(path))

    override suspend fun write(path: String, content: ByteArray) {
        inner.write(resolve(path), content)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        inner.delete(resolve(path), recursive)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        inner.move(resolve(sourcePath), resolve(targetPath))
    }

    override suspend fun createDirectory(path: String) {
        inner.createDirectory(resolve(path))
    }

    override suspend fun openInputStream(path: String): BackendInputStream =
        inner.openInputStream(resolve(path))

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream =
        inner.openOutputStream(resolve(path), sizeBytes)

    override suspend fun duplicate(
        sourcePath: String,
        targetPath: String,
        hasher: Hasher,
        sizeBytes: Long?,
    ): StreamCopyResult = inner.duplicate(resolve(sourcePath), resolve(targetPath), hasher, sizeBytes)

    private fun resolve(path: String): String {
        val normalized = Paths.normalize(path)
        return if (normalized.isEmpty()) prefix else "$prefix/$normalized"
    }

    private fun relativize(path: String): String? {
        val normalized = Paths.normalize(path)
        return when {
            normalized == prefix -> ""
            normalized.startsWith("$prefix/") -> normalized.removePrefix("$prefix/")
            else -> null
        }
    }
}
