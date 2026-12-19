package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProtonBackendTest {
    private lateinit var server: MockProtonServer
    private lateinit var client: HttpClient
    private lateinit var backend: ProtonBackend
    private val crypto = JniProtonCrypto()

    @BeforeTest
    fun setup() = runTest {
        server = MockProtonServer()
        client = HttpClient(CIO)
        backend = ProtonBackend.connect(
            client,
            crypto,
            server.username,
            server.password,
            apiBase = server.apiBase,
            authBase = server.authBase,
        )
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    @Test
    fun writeReadListMetadataRoundtrip() = runTest {
        backend.createDirectory("sub")
        backend.write("sub/hello.txt", "world".encodeToByteArray())
        backend.write("empty.bin", ByteArray(0))

        assertContentEquals("world".encodeToByteArray(), backend.read("sub/hello.txt"))
        assertContentEquals(ByteArray(0), backend.read("empty.bin"))

        val entries = backend.list("")
        assertTrue(entries.any { it.path == "sub" && it.isDirectory })
        assertTrue(entries.any { it.path == "empty.bin" && !it.isDirectory })

        val subEntries = backend.list("sub")
        assertTrue(subEntries.any { it.path == "sub/hello.txt" })

        assertEquals(5L, backend.metadata("sub/hello.txt").sizeBytes)
        assertEquals(0L, backend.metadata("empty.bin").sizeBytes)
    }

    @Test
    fun createDirectoryAndListChildren() = runTest {
        backend.createDirectory("dir1")
        backend.createDirectory("dir1/dir2")
        backend.write("dir1/dir2/file.txt", "content".encodeToByteArray())

        val rootEntries = backend.list("")
        assertTrue(rootEntries.any { it.path == "dir1" && it.isDirectory })

        val dir1Entries = backend.list("dir1")
        assertTrue(dir1Entries.any { it.path == "dir1/dir2" && it.isDirectory })

        val dir2Entries = backend.list("dir1/dir2")
        assertTrue(dir2Entries.any { it.path == "dir1/dir2/file.txt" && !it.isDirectory })
    }

    @Test
    fun deleteRemovesFile() = runTest {
        backend.write("todelete.txt", "data".encodeToByteArray())
        assertTrue(backend.list("").any { it.path == "todelete.txt" })

        backend.delete("todelete.txt", recursive = false)
        assertFalse(backend.list("").any { it.path == "todelete.txt" })
    }

    @Test
    fun moveRenamesFile() = runTest {
        backend.write("old.txt", "content".encodeToByteArray())
        backend.move("old.txt", "new.txt")

        val entries = backend.list("")
        assertFalse(entries.any { it.path == "old.txt" })
        assertTrue(entries.any { it.path == "new.txt" })
        assertContentEquals("content".encodeToByteArray(), backend.read("new.txt"))
    }

    @Test
    fun readNonExistentThrowsNotFound() = runTest {
        assertFailsWith<NotFoundException> {
            backend.read("nonexistent.txt")
        }
    }

    @Test
    fun metadataNonExistentThrowsNotFound() = runTest {
        assertFailsWith<NotFoundException> {
            backend.metadata("nonexistent.txt")
        }
    }

    @Test
    fun largeFileRoundtrip() = runTest {
        val content = ByteArray(100 * 1024) { (it % 251).toByte() }
        backend.write("large.bin", content)
        assertContentEquals(content, backend.read("large.bin"))
        assertEquals(content.size.toLong(), backend.metadata("large.bin").sizeBytes)
    }

    @Test
    fun specialCharacterNames() = runTest {
        val path = "my dir/Äpfel & Co.txt"
        backend.createDirectory("my dir")
        backend.write(path, "special".encodeToByteArray())
        assertContentEquals("special".encodeToByteArray(), backend.read(path))
    }

    @Test
    fun wrongPasswordThrows() = runTest {
        val badClient = HttpClient(CIO)
        try {
            assertFailsWith<BackendException> {
                ProtonBackend.connect(
                    badClient,
                    crypto,
                    server.username,
                    "wrong-password",
                    apiBase = server.apiBase,
                    authBase = server.authBase,
                )
            }
        } finally {
            badClient.close()
        }
    }
}
