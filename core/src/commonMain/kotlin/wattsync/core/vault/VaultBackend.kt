package wattsync.core.vault

import kotlinx.coroutines.CancellationException
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.exists
import wattsync.core.spi.metadataOrNull

/**
 * A decrypted view of any backend, and the only place encryption lives.
 *
 * Two readers can share one vault — a desktop client and a scheduled run, or two pairs — because
 * the format has no shared index to disagree about: a directory is a storage directory of one
 * object per child, and a name encrypts to the same bytes for everyone holding the key. That
 * tolerance is why nothing here takes a lock. It is also why the two writes that create a directory
 * have to be done in an order a second client can lose honestly: see [resolveDir].
 */
class VaultBackend(
    private val inner: Backend,
    private val vault: Vault,
    private val allowRepair: Boolean = false,
) : Backend {

    private data class ResolvedDir(val cipherPath: String, val dirId: String)

    /** Wipes the vault key. The backend must not be used afterwards. */
    fun close() = vault.close()

    /** The `d/` directories nothing in this vault points at. Reported, never removed. */
    suspend fun unreachableDataDirectories(): List<String> =
        VaultDiagnostics.unreachableDataDirectories(inner, vault)

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val resolved = resolveDir(normalized, create = false)
            ?: throw NotFoundException("not found: ${path.ifEmpty { "/" }}")
        requireContentDirectory(normalized, resolved)
        val out = mutableListOf<FileEntry>()
        listInto(normalized, resolved, out)
        return out
    }

    private suspend fun listInto(cleartextDir: String, resolved: ResolvedDir, out: MutableList<FileEntry>) {
        val children = inner.list(resolved.cipherPath)
            .filter { Paths.parent(it.path) == resolved.cipherPath }
        for (child in children) {
            val name = Paths.name(child.path)
            if (name in Vault.TYPE_FILES) continue
            when {
                child.isDirectory && name.endsWith(Vault.DEFLATED_SUFFIX) -> {
                    val fullCipherName = inner.read(Paths.join(child.path, Vault.INFLATED_FILE_NAME)).decodeToString()
                    val cleartextName = vault.decryptName(resolved.dirId, fullCipherName.removeSuffix(Vault.FILE_SUFFIX))
                    val cleartextPath = Paths.join(cleartextDir, cleartextName)
                    when {
                        inner.exists(Paths.join(child.path, Vault.DIR_FILE_NAME)) -> {
                            out.add(FileEntry(cleartextPath, true, null, child.modifiedAtEpochMillis, null))
                            val subDirId = inner.read(Paths.join(child.path, Vault.DIR_FILE_NAME)).decodeToString()
                            val contentPath = vault.dirPath(subDirId)
                            requireContentDirectory(cleartextPath, ResolvedDir(contentPath, subDirId))
                            listInto(cleartextPath, ResolvedDir(contentPath, subDirId), out)
                        }
                        inner.exists(Paths.join(child.path, Vault.CONTENTS_FILE_NAME)) -> {
                            val meta = inner.metadata(Paths.join(child.path, Vault.CONTENTS_FILE_NAME))
                            out.add(
                                FileEntry(
                                    cleartextPath,
                                    false,
                                    vault.plaintextSize(meta.sizeBytes),
                                    child.modifiedAtEpochMillis,
                                    null,
                                ),
                            )
                        }
                    }
                }
                child.isDirectory && name.endsWith(Vault.FILE_SUFFIX) -> {
                    if (inner.exists(Paths.join(child.path, Vault.SYMLINK_FILE_NAME))) continue
                    if (!inner.exists(Paths.join(child.path, Vault.DIR_FILE_NAME))) continue
                    val cleartextName = vault.decryptName(resolved.dirId, name.removeSuffix(Vault.FILE_SUFFIX))
                    val cleartextPath = Paths.join(cleartextDir, cleartextName)
                    out.add(FileEntry(cleartextPath, true, null, child.modifiedAtEpochMillis, null))
                    val subDirId = inner.read(Paths.join(child.path, Vault.DIR_FILE_NAME)).decodeToString()
                    val contentPath = vault.dirPath(subDirId)
                    requireContentDirectory(cleartextPath, ResolvedDir(contentPath, subDirId))
                    listInto(cleartextPath, ResolvedDir(contentPath, subDirId), out)
                }
                !child.isDirectory && name.endsWith(Vault.FILE_SUFFIX) -> {
                    val cleartextName = vault.decryptName(resolved.dirId, name.removeSuffix(Vault.FILE_SUFFIX))
                    val cleartextPath = Paths.join(cleartextDir, cleartextName)
                    val cipherSize = child.sizeBytes ?: inner.metadata(child.path).sizeBytes
                    out.add(
                        FileEntry(
                            cleartextPath,
                            false,
                            vault.plaintextSize(cipherSize),
                            child.modifiedAtEpochMillis,
                            null,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return FileMetadata(0, null, null, isDirectory = true)
        val resolved = resolveDir(Paths.parent(normalized), create = false)
            ?: throw NotFoundException("not found: $path")
        val node = nodePath(resolved, Paths.name(normalized))
        if (inner.exists(Paths.join(node, Vault.DIR_FILE_NAME))) {
            val meta = inner.metadata(node)
            return FileMetadata(0, meta.modifiedAtEpochMillis, null, isDirectory = true)
        }
        val meta = try {
            inner.metadata(fileContentPath(resolved, Paths.name(normalized)))
        } catch (e: NotFoundException) {
            throw NotFoundException("not found: $path", e)
        }
        return FileMetadata(vault.plaintextSize(meta.sizeBytes), meta.modifiedAtEpochMillis, null, isDirectory = false)
    }

    override suspend fun read(path: String): ByteArray {
        val normalized = Paths.normalize(path)
        val resolved = resolveDir(Paths.parent(normalized), create = false)
            ?: throw NotFoundException("not found: $path")
        val encrypted = inner.read(fileContentPath(resolved, Paths.name(normalized)))
        return vault.decryptContent(encrypted)
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val resolved = resolveDir(Paths.parent(normalized), create = true)
            ?: throw BackendException("cannot resolve parent of $path")
        val name = Paths.name(normalized)
        val encryptedName = vault.encryptName(resolved.dirId, name) + Vault.FILE_SUFFIX
        val encrypted = vault.encryptContent(content)
        if (encryptedName.length > vault.shorteningThreshold) {
            val nodePath = Paths.join(resolved.cipherPath, vault.shortenName(encryptedName))
            inner.createDirectory(nodePath)
            inner.write(Paths.join(nodePath, Vault.INFLATED_FILE_NAME), encryptedName.encodeToByteArray())
            inner.write(Paths.join(nodePath, Vault.CONTENTS_FILE_NAME), encrypted)
        } else {
            inner.write(Paths.join(resolved.cipherPath, encryptedName), encrypted)
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete vault root")
        if (!recursive) refuseNonEmptyDirectory(normalized)
        val resolved = resolveDir(Paths.parent(normalized), create = false) ?: return
        val node = nodePath(resolved, Paths.name(normalized))
        if (!inner.exists(node)) return
        val dirIds = mutableListOf<String>()
        collectDirIds(node, dirIds)
        inner.delete(node, recursive = true)
        for (dirId in dirIds.distinct()) {
            try {
                inner.delete(vault.dirPath(dirId), recursive = true)
            } catch (e: NotFoundException) {
            }
        }
    }

    /**
     * The delete below removes a directory tree through the vault layout, so `recursive = false`
     * needs the same guard the plain backends have: a caller that asked for the safe delete of one
     * path must not lose a folder. A path that is absent, or is a file, needs no guard.
     */
    private suspend fun refuseNonEmptyDirectory(normalized: String) {
        val self = metadataOrNull(normalized) ?: return
        if (!self.isDirectory) return
        if (list(normalized).isNotEmpty()) {
            throw BackendException(
                "refusing to delete the non-empty directory $normalized without recursive",
            )
        }
    }

    private suspend fun collectDirIds(node: String, out: MutableList<String>) {
        val meta = inner.metadataOrNull(node) ?: return
        if (!meta.isDirectory) return
        val dirFile = Paths.join(node, Vault.DIR_FILE_NAME)
        val dirMeta = inner.metadataOrNull(dirFile)
        if (dirMeta != null && !dirMeta.isDirectory) {
            out.add(inner.read(dirFile).decodeToString())
        }
        for (child in inner.list(node)) {
            if (child.isDirectory) collectDirIds(child.path, out)
        }
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val src = Paths.normalize(sourcePath)
        val dst = Paths.normalize(targetPath)
        if (Paths.parent(src) == Paths.parent(dst)) {
            val resolved = resolveDir(Paths.parent(src), create = false)
                ?: throw BackendException("not found: $sourcePath")
            val srcNode = nodePath(resolved, Paths.name(src))
            val dstNode = nodePath(resolved, Paths.name(dst))
            val srcShortened = Paths.name(srcNode).endsWith(Vault.DEFLATED_SUFFIX)
            val dstShortened = Paths.name(dstNode).endsWith(Vault.DEFLATED_SUFFIX)
            if (srcShortened == dstShortened && inner.exists(srcNode)) {
                inner.move(srcNode, dstNode)
                if (dstShortened) {
                    val fullName = vault.encryptName(resolved.dirId, Paths.name(dst)) + Vault.FILE_SUFFIX
                    inner.write(Paths.join(dstNode, Vault.INFLATED_FILE_NAME), fullName.encodeToByteArray())
                }
                return
            }
        }
        copyAndDelete(src, dst)
    }

    private suspend fun copyAndDelete(src: String, dst: String) {
        val meta = metadata(src)
        if (meta.isDirectory) {
            val srcResolved = resolveDir(Paths.parent(src), create = false)
                ?: throw BackendException("not found: $src")
            val srcNode = nodePath(srcResolved, Paths.name(src))
            val dirId = inner.read(Paths.join(srcNode, Vault.DIR_FILE_NAME)).decodeToString()
            val dstResolved = resolveDir(Paths.parent(dst), create = true)
                ?: throw BackendException("cannot resolve parent of $dst")
            val dstNode = nodePath(dstResolved, Paths.name(dst))
            inner.createDirectory(dstNode)
            if (Paths.name(dstNode).endsWith(Vault.DEFLATED_SUFFIX)) {
                val fullName = vault.encryptName(dstResolved.dirId, Paths.name(dst)) + Vault.FILE_SUFFIX
                inner.write(Paths.join(dstNode, Vault.INFLATED_FILE_NAME), fullName.encodeToByteArray())
            }
            inner.write(Paths.join(dstNode, Vault.DIR_FILE_NAME), dirId.encodeToByteArray())
            inner.delete(srcNode, recursive = true)
        } else {
            write(dst, read(src))
            delete(src, recursive = false)
        }
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        if (resolveDir(normalized, create = true) == null) {
            throw BackendException("mkdir failed: $path")
        }
    }

    /**
     * Resolves a cleartext directory to the storage directory holding its children.
     *
     * Creating one is two writes — the node that holds `dir.c9r`, and the `d/` directory the id in
     * that file points at — and a second client can be doing the same thing at the same time. So a
     * create here never overwrites a `dir.c9r` that exists: it writes one only when none is there,
     * then reads back whatever won. A client that lost therefore adopts the winner's id instead of
     * writing its children into a directory nobody will ever reference again.
     */
    private suspend fun resolveDir(cleartextDir: String, create: Boolean): ResolvedDir? {
        val normalized = Paths.normalize(cleartextDir)
        var cipherPath = vault.dirPath("")
        var dirId = ""
        if (normalized.isEmpty()) return ResolvedDir(cipherPath, dirId)
        for (segment in normalized.split('/')) {
            val encryptedName = vault.encryptName(dirId, segment) + Vault.FILE_SUFFIX
            val shortened = encryptedName.length > vault.shorteningThreshold
            val nodeName = if (shortened) vault.shortenName(encryptedName) else encryptedName
            val nodePath = Paths.join(cipherPath, nodeName)
            if (inner.exists(nodePath)) {
                val meta = inner.metadata(nodePath)
                if (!meta.isDirectory) {
                    throw BackendException("path component is a file: $segment")
                }
                dirId = inner.read(Paths.join(nodePath, Vault.DIR_FILE_NAME)).decodeToString()
                cipherPath = vault.dirPath(dirId)
                if (create && allowRepair && inner.metadataOrNull(cipherPath) == null) {
                    inner.createDirectory(cipherPath)
                }
            } else if (create) {
                val proposed = vault.newDirId()
                val created = createDirectoryToleratingRace(nodePath)
                if (shortened) {
                    val nameFile = Paths.join(nodePath, Vault.INFLATED_FILE_NAME)
                    if (inner.metadataOrNull(nameFile) == null) {
                        inner.write(nameFile, encryptedName.encodeToByteArray())
                    }
                }
                val dirFile = Paths.join(nodePath, Vault.DIR_FILE_NAME)
                if (inner.metadataOrNull(dirFile) == null) {
                    inner.write(dirFile, proposed.encodeToByteArray())
                }
                val adopted = inner.read(dirFile).decodeToString()
                val adoptedPath = vault.dirPath(adopted)
                if (inner.metadataOrNull(adoptedPath) == null && (created || allowRepair)) {
                    inner.createDirectory(adoptedPath)
                }
                cipherPath = adoptedPath
                dirId = adopted
            } else {
                return null
            }
        }
        return ResolvedDir(cipherPath, dirId)
    }

    private suspend fun createDirectoryToleratingRace(nodePath: String): Boolean =
        try {
            inner.createDirectory(nodePath)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (inner.metadataOrNull(nodePath) == null) throw e
            false
        }

    /**
     * A directory whose `d/` directory is absent cannot be listed, and an unlistable directory is
     * unknown rather than empty. Naming it here is the difference between a user seeing "not found"
     * on a folder they can see in Cryptomator and a message that says which one is broken and why.
     */
    private suspend fun requireContentDirectory(cleartextDir: String, resolved: ResolvedDir) {
        if (inner.metadataOrNull(resolved.cipherPath) != null) return
        throw VaultContentDirectoryMissingException(
            "the vault directory \"${cleartextDir.ifEmpty { "/" }}\" exists but its content directory is " +
                "missing; another client may have stopped while creating it, so it cannot be listed",
        )
    }

    private fun nodePath(resolved: ResolvedDir, cleartextName: String): String {
        val encryptedName = vault.encryptName(resolved.dirId, cleartextName) + Vault.FILE_SUFFIX
        val nodeName = if (encryptedName.length > vault.shorteningThreshold) {
            vault.shortenName(encryptedName)
        } else {
            encryptedName
        }
        return Paths.join(resolved.cipherPath, nodeName)
    }

    private fun fileContentPath(resolved: ResolvedDir, cleartextName: String): String {
        val node = nodePath(resolved, cleartextName)
        return if (Paths.name(node).endsWith(Vault.DEFLATED_SUFFIX)) {
            Paths.join(node, Vault.CONTENTS_FILE_NAME)
        } else {
            node
        }
    }
}
