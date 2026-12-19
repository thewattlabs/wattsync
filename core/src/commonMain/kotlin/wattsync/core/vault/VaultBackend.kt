package wattsync.core.vault

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.BackendInputStream
import wattsync.core.spi.BackendOutputStream
import wattsync.core.spi.DEFAULT_CHUNK_SIZE
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.exists
import wattsync.core.spi.metadataOrNull

class VaultBackend(private val inner: Backend, private val vault: Vault) : Backend {

    private data class ResolvedDir(val cipherPath: String, val dirId: String)

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val resolved = resolveDir(normalized, create = false)
            ?: throw BackendException("vault directory is missing or unreadable: ${path.ifEmpty { "/" }}")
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
                            listInto(cleartextPath, ResolvedDir(vault.dirPath(subDirId), subDirId), out)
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
                    listInto(cleartextPath, ResolvedDir(vault.dirPath(subDirId), subDirId), out)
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
        val input = openInputStream(path)
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        val buffer = ByteArray(DEFAULT_CHUNK_SIZE)
        try {
            while (true) {
                val read = input.read(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) continue
                chunks.add(buffer.copyOf(read))
                total += read
            }
        } finally {
            input.close()
        }
        val out = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val target = prepareFileWrite(normalized)
        inner.write(target, vault.encryptContent(content))
    }

    override suspend fun openInputStream(path: String): BackendInputStream {
        val normalized = Paths.normalize(path)
        val resolved = resolveDir(Paths.parent(normalized), create = false)
            ?: throw NotFoundException("not found: $path")
        val source = inner.openInputStream(fileContentPath(resolved, Paths.name(normalized)))
        val header = ByteArray(Vault.HEADER_LEN.toInt())
        try {
            readFully(source, header)
        } catch (e: Exception) {
            try {
                source.close()
            } catch (cleanupFailure: Exception) {
                e.addSuppressed(cleanupFailure)
            }
            throw e
        }
        return VaultContentInputStream(source, header)
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        val target = prepareFileWrite(Paths.normalize(path))
        val ciphertextSize = sizeBytes?.let { size ->
            if (size == 0L) {
                Vault.HEADER_LEN
            } else {
                val chunks = (size + Vault.CHUNK_CLEARTEXT_LEN - 1) / Vault.CHUNK_CLEARTEXT_LEN
                Vault.HEADER_LEN + size + chunks * (Vault.CHUNK_CIPHERTEXT_LEN - Vault.CHUNK_CLEARTEXT_LEN)
            }
        }
        val sink = inner.openOutputStream(target, ciphertextSize)
        val header = vault.newContentHeader()
        try {
            sink.write(header, 0, header.size)
        } catch (e: Exception) {
            try {
                sink.close()
            } catch (cleanupFailure: Exception) {
                e.addSuppressed(cleanupFailure)
            }
            throw e
        }
        return VaultContentOutputStream(sink, header)
    }

    /**
     * Resolves the stored name of [normalized] for writing, creating the parent and the shortened
     * name node exactly like a buffered write does.
     */
    private suspend fun prepareFileWrite(normalized: String): String {
        val resolved = resolveDir(Paths.parent(normalized), create = true)
            ?: throw BackendException("cannot resolve parent of $normalized")
        val name = Paths.name(normalized)
        val encryptedName = vault.encryptName(resolved.dirId, name) + Vault.FILE_SUFFIX
        if (encryptedName.length > vault.shorteningThreshold) {
            val nodePath = Paths.join(resolved.cipherPath, vault.shortenName(encryptedName))
            inner.createDirectory(nodePath)
            inner.write(Paths.join(nodePath, Vault.INFLATED_FILE_NAME), encryptedName.encodeToByteArray())
            return Paths.join(nodePath, Vault.CONTENTS_FILE_NAME)
        }
        return Paths.join(resolved.cipherPath, encryptedName)
    }

    private suspend fun readFully(stream: BackendInputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = stream.read(target, offset, target.size - offset)
            if (read < 0) {
                throw BackendException("vault file is shorter than its header")
            }
            if (read == 0) continue
            offset += read
        }
    }

    /**
     * Decrypts one 32 KiB chunk at a time, so a vault file of any size costs two chunk buffers
     * instead of a copy of the file.
     */
    private inner class VaultContentInputStream(
        private val source: BackendInputStream,
        private val header: ByteArray,
    ) : BackendInputStream {
        private var plaintext = ByteArray(0)
        private var position = 0
        private var index = 0L
        private var exhausted = false
        private val ciphertext = ByteArray(Vault.CHUNK_CIPHERTEXT_LEN.toInt())

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (position >= plaintext.size) {
                if (exhausted) return -1
                if (!loadNextChunk()) return -1
            }
            val count = minOf(length, plaintext.size - position)
            plaintext.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        private suspend fun loadNextChunk(): Boolean {
            var filled = 0
            while (filled < ciphertext.size) {
                val read = source.read(ciphertext, filled, ciphertext.size - filled)
                if (read < 0) break
                if (read == 0) continue
                filled += read
            }
            if (filled == 0) {
                exhausted = true
                return false
            }
            plaintext = vault.decryptContentChunk(header, index, ciphertext.copyOf(filled))
            position = 0
            index++
            return true
        }

        override suspend fun close() {
            source.close()
        }
    }

    /**
     * Encrypts as the caller writes: 32 KiB of cleartext becomes one chunk on the wire, and the
     * final short chunk is flushed on close.
     */
    private inner class VaultContentOutputStream(
        private val sink: BackendOutputStream,
        private val header: ByteArray,
    ) : BackendOutputStream {
        private val pending = ByteArray(Vault.CHUNK_CLEARTEXT_LEN.toInt())
        private var pendingSize = 0
        private var index = 0L

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            var consumed = 0
            while (consumed < length) {
                val take = minOf(length - consumed, pending.size - pendingSize)
                buffer.copyInto(pending, pendingSize, offset + consumed, offset + consumed + take)
                pendingSize += take
                consumed += take
                if (pendingSize == pending.size) {
                    flushChunk(pending.size)
                }
            }
        }

        private suspend fun flushChunk(length: Int) {
            if (length == 0) return
            val encrypted = vault.encryptContentChunk(header, index, pending.copyOf(length))
            sink.write(encrypted, 0, encrypted.size)
            index++
            pendingSize = 0
        }

        override suspend fun close() {
            try {
                flushChunk(pendingSize)
            } finally {
                sink.close()
            }
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete vault root")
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
            } else if (create) {
                val newDirId = vault.newDirId()
                inner.createDirectory(nodePath)
                if (shortened) {
                    inner.write(Paths.join(nodePath, Vault.INFLATED_FILE_NAME), encryptedName.encodeToByteArray())
                }
                inner.write(Paths.join(nodePath, Vault.DIR_FILE_NAME), newDirId.encodeToByteArray())
                cipherPath = vault.dirPath(newDirId)
                inner.createDirectory(cipherPath)
                dirId = newDirId
            } else {
                return null
            }
        }
        return ResolvedDir(cipherPath, dirId)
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
