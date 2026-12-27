package wattsync.core.filen

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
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
                MessageDigestHasher(),
                server.email,
                "wrong password",
                endpoints = endpointsFor(server),
                retry = FilenRetryPolicy.once,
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
    fun writeOverAnExistingFileReplacesItWithoutADuplicate() = runTest {
        backend.write("same.txt", "old".encodeToByteArray())
        backend.write("same.txt", "new".encodeToByteArray())

        assertContentEquals("new".encodeToByteArray(), backend.read("same.txt"))
        assertEquals(1, backend.list("").count { it.path == "same.txt" })
        assertEquals(3L, backend.metadata("same.txt").sizeBytes)
    }

    @Test
    fun aWriteHoldsTheDriveLockAndReleasesIt() = runTest {
        backend.write("locked.txt", "content".encodeToByteArray())

        assertEquals("acquire", server.lockOperations.first())
        assertEquals("release", server.lockOperations.last())
        assertTrue(server.lockOperations.count { it == "acquire" } == 1)
    }

    @Test
    fun aContendedDriveLockRefusesTheWriteWithAnActionableMessage() = runTest {
        server.refuseLock = true

        val error = assertFailsWith<BackendException> {
            backend.write("blocked.txt", "content".encodeToByteArray())
        }
        assertTrue(error.message.orEmpty().contains("write lock"))
        assertFalse(server.requestLog.contains("POST /v3/upload/done"))
    }

    @Test
    fun aSharedFolderIsNotWrittenInto() = runTest {
        backend.createDirectory("shared")
        server.markShared("shared")

        val error = assertFailsWith<BackendException> {
            backend.write("shared/file.txt", byteArrayOf(1))
        }
        assertTrue(error.message.orEmpty().contains("shared or public-linked"))
        assertFalse(backend.list("").any { it.path == "shared/file.txt" })
    }

    @Test
    fun aPublicLinkedFolderIsNotWrittenInto() = runTest {
        backend.createDirectory("published")
        server.markLinked("published")

        val error = assertFailsWith<BackendException> {
            backend.write("published/file.txt", byteArrayOf(1))
        }
        assertTrue(error.message.orEmpty().contains("shared or public-linked"))
    }

    @Test
    fun aFileInsideASharedFolderIsNotDeleted() = runTest {
        backend.write("shared/keep.txt", byteArrayOf(1))
        server.markShared("shared")
        val nextRun = connect(server)

        assertFailsWith<BackendException> {
            nextRun.delete("shared/keep.txt", recursive = false)
        }
        assertTrue(nextRun.list("").any { it.path == "shared/keep.txt" })
    }

    @Test
    fun aTransientServerFailureIsRetried() = runTest {
        val retrying = connect(
            server,
            retry = FilenRetryPolicy(attempts = 3, initialDelayMillis = 0, maxDelayMillis = 0),
        )
        retrying.write("resilient.txt", "content".encodeToByteArray())
        server.failRequests("/v3/dir/content", 2)

        assertTrue(retrying.list("").any { it.path == "resilient.txt" })
        assertTrue(server.requestLog.count { it == "POST /v3/dir/content" } >= 3)
    }

    @Test
    fun aFailedChunkIsSentAgainBeforeTheUploadIsConfirmed() = runTest {
        val content = ByteArray(1024 * 1024 + 10) { 7 }
        server.failChunkUploads(1)

        backend.write("two-chunks.bin", content)

        assertContentEquals(content, backend.read("two-chunks.bin"))
        assertEquals(listOf(0, 1), server.uploadedChunkIndices.sorted())
    }

    @Test
    fun anUploadThatKeepsFailingIsNotConfirmed() = runTest {
        server.failChunkUploads(3)

        assertFailsWith<BackendException> {
            backend.write("broken.bin", ByteArray(1024 * 1024 + 10))
        }
        assertFalse(server.requestLog.contains("POST /v3/upload/done"))
        assertFalse(server.requestLog.contains("POST /v3/upload/empty"))
    }

    @Test
    fun anUnreachableGatewayIsSkippedForTheNextHost() = runTest {
        val failover = connect(server, firstGateway = "http://127.0.0.1:1")

        failover.write("via-mirror.txt", "content".encodeToByteArray())

        assertContentEquals("content".encodeToByteArray(), failover.read("via-mirror.txt"))
    }

    @Test
    fun aFolderAnotherClientCreatedFirstIsAdoptedInsteadOfDuplicated() = runTest {
        backend.write("other.txt", byteArrayOf(1))
        server.winTheRaceToCreate("elsewhere")

        backend.createDirectory("elsewhere")

        assertEquals(1, backend.list("").count { it.path == "elsewhere" })
    }

    @Test
    fun aFileWhoseNameTheListingMissedIsRefused() = runTest {
        backend.write("taken.txt", "old".encodeToByteArray())
        server.hideItemsFromListings = true

        val error = assertFailsWith<BackendException> {
            backend.write("taken.txt", "new".encodeToByteArray())
        }
        assertTrue(error.message.orEmpty().contains("run the pair again"), error.message)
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

    private fun endpointsFor(
        server: MockFilenServer,
        firstGateway: String? = null,
    ): FilenEndpoints {
        val gateway = listOfNotNull(firstGateway) + server.url
        return FilenEndpoints(
            gateway = gateway,
            ingest = listOf(server.url),
            egest = listOf(server.url),
        )
    }

    private suspend fun connect(
        server: MockFilenServer,
        rootPath: String = "",
        retry: FilenRetryPolicy = FilenRetryPolicy.once,
        firstGateway: String? = null,
    ): FilenBackend = FilenBackend.connect(
        client,
        crypto,
        MessageDigestHasher(),
        server.email,
        server.password,
        rootPath = rootPath,
        endpoints = endpointsFor(server, firstGateway),
        retry = retry,
    )
}
