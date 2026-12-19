package wattsync.core.filen

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.BackendException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FilenBackendTest {
    private lateinit var server: MockFilenServer
    private lateinit var client: HttpClient
    private lateinit var backend: FilenBackend
    private val crypto = JniFilenCrypto()
    private val oldMasterKey = "previous-master-key"

    @BeforeTest
    fun setup() = runTest {
        server = MockFilenServer(previousMasterKey = oldMasterKey)
        client = HttpClient(CIO)
        backend = connect(server)
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    @Test
    fun writeReadListMetadataAndEmptyFileRoundtrip() = runTest {
        backend.write("sub/hello.txt", "world".encodeToByteArray())
        backend.write("empty.bin", ByteArray(0))

        assertContentEquals("world".encodeToByteArray(), backend.read("sub/hello.txt"))
        assertContentEquals(ByteArray(0), backend.read("empty.bin"))
        val entries = backend.list("")
        val file = entries.first { it.path == "sub/hello.txt" }
        assertFalse(file.isDirectory)
        assertEquals(5L, file.sizeBytes)
        assertTrue(file.modifiedAtEpochMillis != null)
        assertTrue(file.etag != null)
        assertTrue(entries.any { it.path == "sub" && it.isDirectory })
        assertEquals(5L, backend.metadata("sub/hello.txt").sizeBytes)
        assertEquals(0L, backend.metadata("empty.bin").sizeBytes)
        assertEquals("Bearer ${server.apiKey}", server.lastAuthorization)
    }

    @Test
    fun multiChunkFileAndSpecialNamesRoundtrip() = runTest {
        val content = ByteArray(1024 * 1024 + 123) { (it % 251).toByte() }
        val path = "my dir/Äpfel & Co.bin"
        backend.write(path, content)

        assertContentEquals(content, backend.read(path))
        assertEquals(content.size.toLong(), backend.metadata(path).sizeBytes)
        assertTrue(backend.list("").any { it.path == path })
    }

    @Test
    fun moveOverwritesAndRenamesFiles() = runTest {
        backend.write("a.txt", "one".encodeToByteArray())
        backend.write("b.txt", "two".encodeToByteArray())
        backend.move("a.txt", "b.txt")

        assertContentEquals("one".encodeToByteArray(), backend.read("b.txt"))
        assertFailsWith<BackendException> { backend.read("a.txt") }

        backend.move("b.txt", "renamed.txt")
        assertContentEquals("one".encodeToByteArray(), backend.read("renamed.txt"))
        assertFailsWith<BackendException> { backend.read("b.txt") }
    }

    @Test
    fun recursiveDeleteAndMissingDelete() = runTest {
        backend.write("a/b/c.txt", byteArrayOf(1))
        assertFailsWith<BackendException> { backend.delete("a", recursive = false) }
        backend.delete("a", recursive = true)

        assertTrue(backend.list("").isEmpty())
        backend.delete("missing.txt", recursive = false)
    }

    @Test
    fun createDirectoryIsIdempotentAndRootPathScopesBackend() = runTest {
        backend.createDirectory("x/y")
        backend.createDirectory("x/y")
        val scoped = connect(server, rootPath = "x/y")
        scoped.write("inside.txt", "scoped".encodeToByteArray())

        assertContentEquals("scoped".encodeToByteArray(), scoped.read("inside.txt"))
        assertTrue(scoped.list("").any { it.path == "inside.txt" })
        assertContentEquals("scoped".encodeToByteArray(), backend.read("x/y/inside.txt"))
        assertTrue(backend.list("").any { it.path == "x/y" && it.isDirectory })
    }

    @Test
    fun caseInsensitivePathLookupMatchesFilenNames() = runTest {
        backend.write("ReadMe.txt", "content".encodeToByteArray())

        assertContentEquals("content".encodeToByteArray(), backend.read("readme.txt"))
    }

    @Test
    fun moveAcrossDirectoriesUpdatesParent() = runTest {
        backend.write("a/file.txt", "content".encodeToByteArray())
        backend.createDirectory("b")

        backend.move("a/file.txt", "b/new.txt")

        assertContentEquals("content".encodeToByteArray(), backend.read("b/new.txt"))
        assertFailsWith<BackendException> { backend.read("a/file.txt") }
    }

    @Test
    fun moveDirectoryPreservesChildren() = runTest {
        backend.write("a/sub/file.txt", "content".encodeToByteArray())
        backend.createDirectory("archive")

        backend.move("a", "archive/a")

        assertContentEquals("content".encodeToByteArray(), backend.read("archive/a/sub/file.txt"))
        assertFailsWith<BackendException> { backend.read("a/sub/file.txt") }
    }

    @Test
    fun previousMasterKeyCanDecryptExistingMetadata() = runTest {
        backend.write("old.txt", "old content".encodeToByteArray())
        server.reencryptOnlyFileMetadata(oldMasterKey)

        assertTrue(backend.list("").any { it.path == "old.txt" })
        assertContentEquals("old content".encodeToByteArray(), backend.read("old.txt"))
    }

    @Test
    fun authV3Roundtrip() = runTest {
        val v3Server = MockFilenServer(authVersion = 3)
        try {
            val v3Backend = connect(v3Server)
            val content = ByteArray(4097) { (it % 239).toByte() }
            v3Backend.write("v3/data.bin", content)

            assertContentEquals(content, v3Backend.read("v3/data.bin"))
            assertTrue(v3Backend.list("").any { it.path == "v3/data.bin" })
        } finally {
            v3Server.close()
        }
    }

    @Test
    fun wrongPasswordIsRejected() = runTest {
        val error = assertFailsWith<BackendException> {
            FilenBackend.connect(
                client,
                crypto,
                server.email,
                "wrong password",
                gatewayUrl = server.url,
                ingestUrl = server.url,
                egestUrl = server.url,
            )
        }
        assertTrue(error.message.orEmpty().contains("invalid login"))
    }

    @Test
    fun unsupportedAuthVersionIsRejected() = runTest {
        val legacyServer = MockFilenServer(authVersion = 1)
        try {
            val error = assertFailsWith<BackendException> { connect(legacyServer) }
            assertTrue(error.message.orEmpty().contains("auth version 1"))
        } finally {
            legacyServer.close()
        }
    }

    @Test
    fun tamperedChunkIsRejected() = runTest {
        backend.write("file.bin", "authenticated content".encodeToByteArray())
        server.corruptOnlyFileChunk()

        assertFailsWith<BackendException> { backend.read("file.bin") }
    }

    @Test
    fun legacyFileVersionIsRejected() = runTest {
        backend.write("legacy.bin", "content".encodeToByteArray())
        server.setOnlyFileVersion(1)

        val error = assertFailsWith<BackendException> { backend.read("legacy.bin") }
        assertTrue(error.message.orEmpty().contains("version 1"))
    }

    private suspend fun connect(server: MockFilenServer, rootPath: String = ""): FilenBackend =
        FilenBackend.connect(
            client,
            crypto,
            server.email,
            server.password,
            rootPath = rootPath,
            gatewayUrl = server.url,
            ingestUrl = server.url,
            egestUrl = server.url,
        )

    @Test
    fun aStreamedUploadProducesTheSameFileAndDigestsAsABufferedWrite() = runTest {
        val content = ByteArray(2 * 1024 * 1024 + 4096) { (it % 251).toByte() }

        backend.write("buffered.bin", content)
        val stream = backend.openOutputStream("streamed.bin", content.size.toLong())
        var offset = 0
        while (offset < content.size) {
            val chunk = minOf(64 * 1024, content.size - offset)
            stream.write(content, offset, chunk)
            offset += chunk
        }
        stream.close()

        assertContentEquals(content, backend.read("streamed.bin"))
        assertEquals(
            backend.metadata("buffered.bin").etag,
            backend.metadata("streamed.bin").etag,
            "the streamed upload must record the same plaintext digest",
        )
        assertEquals(content.size.toLong(), backend.metadata("streamed.bin").sizeBytes)
    }

    @Test
    fun aStreamedUploadOfAnEmptyFileUsesTheEmptyUpload() = runTest {
        val stream = backend.openOutputStream("empty.bin", 0)
        stream.close()

        assertContentEquals(ByteArray(0), backend.read("empty.bin"))
        assertEquals(0L, backend.metadata("empty.bin").sizeBytes)
    }

    @Test
    fun streamingWithoutAKnownSizeFallsBackToABufferedWrite() = runTest {
        val stream = backend.openOutputStream("unknown.bin", null)
        stream.write("payload".encodeToByteArray(), 0, 7)
        stream.close()

        assertContentEquals("payload".encodeToByteArray(), backend.read("unknown.bin"))
    }

    @Test
    fun aDownloadCanBeReadInChunksAcrossChunkBoundaries() = runTest {
        val content = ByteArray(1024 * 1024 + 123) { (it % 251).toByte() }
        backend.write("big.bin", content)

        val input = backend.openInputStream("big.bin")
        val collected = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(7 * 4096)
        try {
            while (true) {
                val read = input.read(buffer, 0, buffer.size)
                if (read < 0) break
                collected.write(buffer, 0, read)
            }
        } finally {
            input.close()
        }

        assertContentEquals(content, collected.toByteArray())
    }

    @Test
    fun anAccountThatNeedsATwoFactorCodeExplainsWhatToDo() = runTest {
        val guarded = MockFilenServer(requiredTwoFactorCode = "123456")
        try {
            val error = assertFailsWith<FilenLoginRejectedException> { connect(guarded) }
            assertTrue(error.message.orEmpty().contains("two-factor"))
            assertTrue(error.message.orEmpty().contains("code"))

            val backendWithCode = FilenBackend.connect(
                client,
                crypto,
                guarded.email,
                guarded.password,
                twoFactorCode = "123456",
                gatewayUrl = guarded.url,
                ingestUrl = guarded.url,
                egestUrl = guarded.url,
            )
            backendWithCode.write("file.txt", "content".encodeToByteArray())
            assertContentEquals("content".encodeToByteArray(), backendWithCode.read("file.txt"))
        } finally {
            guarded.close()
        }
    }
}
