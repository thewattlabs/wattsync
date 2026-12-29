package wattsync.core.vault

import kotlinx.coroutines.CancellationException
import wattsync.core.log.DebugLog
import wattsync.core.log.NoOpDebugLog
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.Streaming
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
    private val debugLog: DebugLog = NoOpDebugLog,
) : Backend {

    private var notedWholeFileFallback: Boolean = false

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

    /**
     * The vault's own format, a chunk at a time, over the inner backend's streams.
     *
     * This is the streaming the epic could not stop at the transport: a pair on a vault is only as streamed as the
     * format is, and Cryptomator's is a 68-byte header, a content key sealed inside it, and 32 KiB chunks each bound to
     * its index and to that header. A read decrypts one chunk at a time and never holds the file; a write seals each
     * chunk as its buffer fills and emits the header first, so what lands on the inner backend is a file `cryptofs`
     * reads. Nothing about the format is re-derived here — [Vault.openFileEncryptor] is the same state machine the
     * one-shot path uses, which `crypto-core`'s tests hold byte for byte against it.
     *
     * `null` when the inner backend cannot stream: the whole-file path below is unchanged and correct, and a vault over
     * a transport without streams pays the ceiling and nothing else.
     */
    override val streaming: Streaming? = inner.streaming?.let { innerStreaming: Streaming ->
        object : Streaming {

            override suspend fun openSource(path: String): ByteSource {
                val normalized = Paths.normalize(path)
                val resolved = resolveDir(Paths.parent(normalized), create = false)
                    ?: throw NotFoundException("not found: $path")
                val cipher = fileContentPath(resolved, Paths.name(normalized))
                return VaultSource(vault, innerStreaming.openSource(cipher))
            }

            override suspend fun openSink(path: String): ByteSink {
                val normalized = Paths.normalize(path)
                val resolved = resolveDir(Paths.parent(normalized), create = true)
                    ?: throw BackendException("cannot resolve parent of $path")
                val name = Paths.name(normalized)
                val encryptedName = vault.encryptName(resolved.dirId, name) + Vault.FILE_SUFFIX
                val cipher = if (encryptedName.length > vault.shorteningThreshold) {
                    val nodePath = Paths.join(resolved.cipherPath, vault.shortenName(encryptedName))
                    inner.createDirectory(nodePath)
                    inner.write(Paths.join(nodePath, Vault.INFLATED_FILE_NAME), encryptedName.encodeToByteArray())
                    Paths.join(nodePath, Vault.CONTENTS_FILE_NAME)
                } else {
                    Paths.join(resolved.cipherPath, encryptedName)
                }
                return VaultSink(vault, innerStreaming.openSink(cipher))
            }
        }
    }

    override suspend fun read(path: String): ByteArray {
        noteWholeFileFallback()
        val normalized = Paths.normalize(path)
        val resolved = resolveDir(Paths.parent(normalized), create = false)
            ?: throw NotFoundException("not found: $path")
        val encrypted = inner.read(fileContentPath(resolved, Paths.name(normalized)))
        return vault.decryptContent(encrypted)
    }

    override suspend fun write(path: String, content: ByteArray) {
        noteWholeFileFallback()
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

    /**
     * Says, once, that a file on this vault is being held whole — because the backend underneath cannot stream.
     *
     * A vault over a transport without streams is correct and slower, and the difference is worth a line in the debug log
     * rather than a surprise in a memory profile. It is said on the first whole-file read or write rather than when the
     * backend is built, because a backend nobody reads through owes nobody a note.
     */
    private suspend fun noteWholeFileFallback() {
        if (streaming != null || notedWholeFileFallback) return
        notedWholeFileFallback = true
        debugLog.info(
            TAG,
            "the backend under this vault does not stream, so vault files are read and written whole",
        )
    }

    private fun fileContentPath(resolved: ResolvedDir, cleartextName: String): String {
        val node = nodePath(resolved, cleartextName)
        return if (Paths.name(node).endsWith(Vault.DEFLATED_SUFFIX)) {
            Paths.join(node, Vault.CONTENTS_FILE_NAME)
        } else {
            node
        }
    }

    private companion object {
        const val TAG = "VaultBackend"
    }
}

/**
 * One vault file, decrypted as it is read.
 *
 * The header goes first and is opened into a decryptor before any ciphertext is touched, so a file shorter than a header
 * fails at open rather than producing a plausible empty one. Chunks are then read at the format's own size and handed
 * back a buffer at a time; the plaintext of the chunk just decrypted is what the next `read` serves, so a caller asking
 * for 4 KiB at a time costs one decryption per chunk, not one per read.
 */
private class VaultSource(
    private val vault: Vault,
    private val inner: ByteSource,
) : ByteSource {

    private var decryptor: VaultFileDecryptor? = null
    private var plaintext: ByteArray = ByteArray(0)
    private var served: Int = 0
    private var finished: Boolean = false
    private val scratch = ByteArray(VaultCrypto.VAULT_FILE_CHUNK_CIPHERTEXT_BYTES)

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (finished) return 0
        if (served >= plaintext.size && !fillNextChunk()) {
            finished = true
            return 0
        }
        val count = minOf(length, plaintext.size - served)
        plaintext.copyInto(buffer, offset, served, served + count)
        served += count
        return count
    }

    private suspend fun fillNextChunk(): Boolean {
        val opened = decryptor ?: openDecryptor()
        val read = readFully(scratch, 0, scratch.size)
        if (read <= 0) return false
        plaintext = opened.decryptChunk(if (read == scratch.size) scratch else scratch.copyOf(read))
        served = 0
        return true
    }

    private suspend fun openDecryptor(): VaultFileDecryptor {
        val header = ByteArray(VaultCrypto.VAULT_FILE_HEADER_BYTES)
        val read = readFully(header, 0, header.size)
        if (read < header.size) {
            throw BackendException("vault file shorter than its header: $read bytes")
        }
        val opened = vault.openFileDecryptor(header)
        decryptor = opened
        return opened
    }

    private suspend fun readFully(into: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = inner.read(into, offset + total, length - total)
            if (read <= 0) break
            total += read
        }
        return total
    }

    override suspend fun close() {
        if (finished && decryptor == null) return
        finished = true
        try {
            decryptor?.close()
        } finally {
            decryptor = null
            plaintext = ByteArray(0)
            served = 0
            inner.close()
        }
    }
}

/**
 * One vault file, encrypted as it is written.
 *
 * The first chunk emitted writes the header first, so an empty file still lands as a header and nothing else, which is
 * what the one-shot path produces for an empty file. A failed or abandoned write closes the chunk state and aborts the
 * inner sink, so a half-written ciphertext never becomes a vault file.
 */
private class VaultSink(
    private val vault: Vault,
    private val inner: ByteSink,
) : ByteSink {

    private var encryptor: VaultFileEncryptor? = null
    private val pending = ByteArray(VaultCrypto.VAULT_FILE_CHUNK_BYTES)
    private var filled: Int = 0
    private var headerWritten: Boolean = false
    private var finished: Boolean = false

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the vault sink is closed" }
        var consumed = 0
        while (consumed < length) {
            val take = minOf(pending.size - filled, length - consumed)
            buffer.copyInto(pending, filled, offset + consumed, offset + consumed + take)
            filled += take
            consumed += take
            if (filled == pending.size) emitChunk()
        }
    }

    private suspend fun emitChunk() {
        if (filled == 0) return
        val opened = openEncryptor()
        val ciphertext = opened.encryptChunk(if (filled == pending.size) pending else pending.copyOf(filled))
        inner.write(ciphertext, 0, ciphertext.size)
        filled = 0
    }

    private suspend fun openEncryptor(): VaultFileEncryptor {
        val opened = encryptor
        if (opened != null) return opened
        val fresh = vault.openFileEncryptor()
        val header = fresh.header
        inner.write(header, 0, header.size)
        headerWritten = true
        encryptor = fresh
        return fresh
    }

    override suspend fun flush() {
        inner.flush()
    }

    override suspend fun close() {
        if (finished) return
        finished = true
        try {
            emitChunk()
            if (!headerWritten) openEncryptor()
            encryptor?.close()
            encryptor = null
            inner.close()
        } catch (e: Throwable) {
            closeQuietly()
            inner.abort()
            throw e
        }
    }

    override suspend fun abort() {
        if (finished) return
        finished = true
        closeQuietly()
        inner.abort()
    }

    private fun closeQuietly() {
        try {
            encryptor?.close()
        } catch (e: Exception) {
            // The sink is already being abandoned; the state is dropped either way.
        }
        encryptor = null
        filled = 0
    }
}
