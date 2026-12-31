package wattsync.core.sync

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.local.NioLocalBackend
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.Streaming
import wattsync.core.spi.copyStream
import wattsync.core.state.InMemoryDigestManifestStore

/**
 * The epic's claim, held to a number: a file twice the heap moves through the engines.
 *
 * This runs under `:core:heapCeilingTest`, a task capped at `256m`, so a file of 512 MiB cannot be held by any stage
 * even once — the test does not measure a heap, it makes the ceiling impossible to exceed. The source is generated
 * rather than stored (the point is that nothing holds it), and the target is a real directory on disk, so the bytes do
 * go somewhere and the copy is a copy.
 *
 * What it covers is every path the epic changed: the digest pass that decides, the copy itself, and a `FULL` check of
 * what landed. What would make it fail is exactly what the epic removed: a `read` returning an array, a `write` taking
 * one, or a stage that buffers the file on the way past.
 */
class HeapCeilingTest {

    private val hasher = MessageDigestHasher()
    private val clock = Clock.System

    /**
     * The epic's own number: two gibibytes through a 256 MiB heap.
     *
     * It is eight times the heap rather than twice, because the claim being proved is the one a phone makes — a file far
     * larger than the process is allowed to be. One whole-file array anywhere in the path is an out-of-memory long
     * before the copy, which is what makes a green run mean something.
     */
    private val fileSize = 2L * 1024 * 1024 * 1024

    private val pair = SyncPair(
        id = "pair-1",
        name = "heap ceiling",
        source = EndpointRef(BackendType.LOCAL, "local", "generated", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.LOCAL, "local", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = clock.now(),
    )

    /**
     * A quarter of the ceiling's file, which is still twice this task's heap.
     *
     * The versioned path pays for the previous target as well as the new one, so it runs on a smaller file: what has to
     * be impossible here is holding the *versioned copy* in memory, and 512 MiB cannot be held in a 256 MiB heap any
     * more than 2 GiB can.
     */
    private val versionedSize = fileSize / 4

    @Test
    fun aVersionedPairKeepsTheOldFileWithoutHoldingIt() = runBlocking {
        val root = Files.createTempDirectory("wattsync-heap-versioned").toFile()
        try {
            val target = NioLocalBackend(File(root, "target").apply { mkdirs() })
            val source = GeneratedBackend(versionedSize)
            val seeded = source.streaming!!.openSource(FILE)
            val staging = target.streaming!!.openSink(FILE)
            try {
                copyStream(seeded, staging)
                staging.close()
            } catch (e: Throwable) {
                staging.abort()
                throw e
            } finally {
                seeded.close()
            }

            val manifests = InMemoryDigestManifestStore()
            val run = BackupEngine(hasher, InMemoryTransferLogStore(), manifests = manifests)
                .run(pair.copy(deletionPolicy = DeletionPolicy.VERSIONED), source, target)

            assertEquals(1, run.versionedFiles, "the file that was there is kept before it is replaced")
            assertEquals(1, run.uploadedFiles)
            val kept = File(root, "target/${SyncPaths.VERSIONS_DIR}").walkTopDown().filter { it.isFile }.toList()
            assertEquals(1, kept.size, "one version, and nothing staged left beside it")
            assertEquals(versionedSize, kept.single().length(), "held whole, this would not have fitted")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aFileTwiceTheHeapIsCopiedAndFullyChecked() = runBlocking {
        val root = Files.createTempDirectory("wattsync-heap").toFile()
        try {
            val source = GeneratedBackend(fileSize)
            val target = NioLocalBackend(File(root, "target").apply { mkdirs() })
            val log = InMemoryTransferLogStore()
            val manifests = InMemoryDigestManifestStore()

            val uploaded = BackupEngine(hasher, log, manifests = manifests).run(pair, source, target)

            assertEquals(1, uploaded.uploadedFiles, "the generated file is one upload")
            assertEquals(0, uploaded.failedFiles)
            assertEquals(fileSize, uploaded.uploadedBytes)
            assertEquals(fileSize, File(root, "target/big.bin").length(), "the bytes reached the disk")

            val checked = VerifyEngine(hasher, manifests, log)
                .run(pair, source, target, IntegrityDepth.FULL)

            assertEquals(1, checked.matched, "a FULL pass hashed the five hundred megabytes and matched what was written")
            assertEquals(0, checked.mismatched)
            assertEquals(fileSize, checked.bytesRead, "and it read every byte of it, not a sample")
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * One file of [sizeBytes], produced a buffer at a time and never stored.
     *
     * Everything a whole-file call would need is refused rather than faked: `read` throws and the sink throws, so a
     * stage that fell back to whole files fails loudly instead of quietly passing on a machine with a large heap.
     */
    private class GeneratedBackend(private val sizeBytes: Long) : Backend {

        override val streaming: Streaming = object : Streaming {

            override suspend fun openSource(path: String): ByteSource {
                if (path != FILE) throw NotFoundException("not found: $path")
                return object : ByteSource {
                    private var position = 0L

                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (position >= sizeBytes) return 0
                        val count = minOf(length.toLong(), sizeBytes - position).toInt()
                        for (index in 0 until count) {
                            buffer[offset + index] = byteAt(position + index)
                        }
                        position += count
                        return count
                    }

                    override suspend fun close() = Unit
                }
            }

            override suspend fun openSink(path: String): ByteSink =
                throw BackendException("the generated source is read-only")
        }

        override suspend fun list(path: String): List<FileEntry> = when (path) {
            "" -> listOf(FileEntry(FILE, isDirectory = false, sizeBytes, MODIFIED_AT, etag = null))
            else -> throw NotFoundException("not found: $path")
        }

        override suspend fun metadata(path: String): FileMetadata = when (path) {
            FILE -> FileMetadata(sizeBytes, MODIFIED_AT, etag = null, isDirectory = false)
            else -> throw NotFoundException("not found: $path")
        }

        override suspend fun read(path: String): ByteArray =
            throw BackendException("this test must not read $path whole: it does not fit")

        override suspend fun write(path: String, content: ByteArray) =
            throw BackendException("this test must not write $path whole: it would not fit")

        override suspend fun delete(path: String, recursive: Boolean) = Unit

        override suspend fun move(sourcePath: String, targetPath: String) = Unit

        override suspend fun createDirectory(path: String) = Unit

        private fun byteAt(index: Long): Byte = (index % 251).toByte()
    }

    private companion object {
        const val FILE = "big.bin"
        const val MODIFIED_AT = 1_000L
    }
}
