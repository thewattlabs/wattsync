package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import wattsync.core.local.NioLocalBackend
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.exists
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import wattsync.core.log.DebugLevel
import wattsync.core.log.InMemoryDebugLog
import wattsync.core.spi.Streaming

class VaultBackendTest {

    private lateinit var root: File
    private lateinit var inner: NioLocalBackend
    private lateinit var vaultBackend: VaultBackend
    private val crypto = JniVaultCrypto()

    @BeforeTest
    fun setup() = runTest {
        root = Files.createTempDirectory("wattsync-vault-test").toFile()
        inner = NioLocalBackend(root)
        val vault = VaultManager.create(inner, crypto, "test-passphrase")
        vaultBackend = VaultBackend(inner, vault)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    /**
     * A vault whose transport cannot stream still works, and says so once.
     *
     * The streamed path is only as good as the backend underneath it: a vault over a whole-file transport holds the file,
     * which is correct and slower, and the difference belongs in the debug log rather than in a memory profile. The note
     * is said on the first whole-file read or write, not when the backend is built.
     */
    @Test
    fun aVaultOverAWholeFileBackendSaysSoOnceAndStillWorks() = runTest {
        val wholeFileOnly = object : Backend by inner {
            override val streaming: Streaming? get() = null
        }
        val debugLog = InMemoryDebugLog()
        val vault = VaultManager.unlock(wholeFileOnly, crypto, "test-passphrase")
        val held = VaultBackend(wholeFileOnly, vault, debugLog = debugLog)

        assertNull(held.streaming, "a vault cannot stream what its transport cannot")
        held.write("a.txt", "first".encodeToByteArray())
        held.read("a.txt")
        held.write("b.txt", "second".encodeToByteArray())
        held.read("b.txt")

        assertContentEquals("second".encodeToByteArray(), held.read("b.txt"))
        val notes = debugLog.entries(DebugLevel.DEBUG).filter { it.message.contains("does not stream") }
        assertEquals(1, notes.size, "the note is said once, not once per file: ${notes.map { it.message }}")
    }

    @Test
    fun writeReadRoundtrip() = runTest {
        vaultBackend.write("hello.txt", "secret content".encodeToByteArray())
        assertContentEquals("secret content".encodeToByteArray(), vaultBackend.read("hello.txt"))
    }

    @Test
    fun nestedDirectoriesRoundtrip() = runTest {
        vaultBackend.write("a/b/c/deep.txt", "deep".encodeToByteArray())
        assertContentEquals("deep".encodeToByteArray(), vaultBackend.read("a/b/c/deep.txt"))
        val paths = vaultBackend.list("").map { it.path }.toSet()
        assertEquals(setOf("a", "a/b", "a/b/c", "a/b/c/deep.txt"), paths)
        assertTrue(vaultBackend.list("").first { it.path == "a" }.isDirectory)
    }

    @Test
    fun ciphertextStructureIsEncrypted() = runTest {
        vaultBackend.write("visible-name.txt", "content".encodeToByteArray())
        val rawEntries = inner.list("")
        assertFalse(rawEntries.any { it.path.contains("visible-name") })
        assertTrue(inner.exists(Vault.MASTERKEY_FILE_NAME))
        assertTrue(inner.exists(Vault.VAULT_CONFIG_FILE_NAME))
        val encryptedFile = rawEntries.first { !it.isDirectory && it.path.endsWith(Vault.FILE_SUFFIX) }
        val rawContent = inner.read(encryptedFile.path)
        assertFalse(rawContent.decodeToString().contains("content"))
        assertTrue(rawEntries.any { it.path.startsWith(Vault.DATA_DIR + "/") })
    }

    @Test
    fun longNamesAreShortened() = runTest {
        val longName = "x".repeat(300) + ".txt"
        vaultBackend.write(longName, "long".encodeToByteArray())
        assertContentEquals("long".encodeToByteArray(), vaultBackend.read(longName))
        val paths = vaultBackend.list("").map { it.path }
        assertTrue(paths.contains(longName))
        val rawNames = inner.list("").map { Paths.name(it.path) }
        assertTrue(rawNames.any { it.endsWith(Vault.DEFLATED_SUFFIX) })
    }

    @Test
    fun metadataReportsPlaintextSize() = runTest {
        val content = ByteArray(50_000) { (it % 251).toByte() }
        vaultBackend.write("sized.bin", content)
        val meta = vaultBackend.metadata("sized.bin")
        assertEquals(50_000, meta.sizeBytes)
        assertFalse(meta.isDirectory)
        assertTrue(vaultBackend.metadata("").isDirectory)
    }

    @Test
    fun deleteRemovesFilesAndDirectories() = runTest {
        vaultBackend.write("dir/file.txt", "content".encodeToByteArray())
        vaultBackend.delete("dir/file.txt", recursive = false)
        assertFalse(vaultBackend.list("").any { it.path == "dir/file.txt" })
        vaultBackend.delete("dir", recursive = true)
        assertFalse(vaultBackend.list("").any { it.path == "dir" })
    }

    @Test
    fun moveRenamesWithinSameDirectory() = runTest {
        vaultBackend.write("old.txt", "content".encodeToByteArray())
        vaultBackend.move("old.txt", "new.txt")
        assertContentEquals("content".encodeToByteArray(), vaultBackend.read("new.txt"))
        assertFailsWith<BackendException> { vaultBackend.read("old.txt") }
    }

    @Test
    fun moveAcrossDirectoriesCopies() = runTest {
        vaultBackend.write("a/file.txt", "content".encodeToByteArray())
        vaultBackend.createDirectory("b")
        vaultBackend.move("a/file.txt", "b/file.txt")
        assertContentEquals("content".encodeToByteArray(), vaultBackend.read("b/file.txt"))
        assertFailsWith<BackendException> { vaultBackend.read("a/file.txt") }
    }

    @Test
    fun unlockWithWrongPassphraseFails() = runTest {
        assertFailsWith<Exception> {
            VaultManager.unlock(inner, crypto, "wrong-passphrase")
        }
    }

    @Test
    fun emptyFileRoundtrip() = runTest {
        vaultBackend.write("empty.txt", ByteArray(0))
        assertEquals(0, vaultBackend.read("empty.txt").size)
        assertEquals(0, vaultBackend.metadata("empty.txt").sizeBytes)
    }

    /**
     * A directory node with no `d/` directory behind it cannot be listed. Saying so, and naming it,
     * is the difference between a user seeing "not found" on a folder they can see in Cryptomator
     * and being told which folder is broken — and it is never read as an empty directory, because a
     * directory that cannot be read is unknown.
     */
    @Test
    fun aMissingContentDirectoryIsNamedRatherThanListedAsEmpty() = runTest {
        vaultBackend.createDirectory("docs")
        vaultBackend.write("docs/report.txt", "secret".encodeToByteArray())
        inner.delete(contentDirectoryOf("docs"), recursive = true)

        val failure = assertFailsWith<VaultContentDirectoryMissingException> {
            vaultBackend.list("")
        }

        assertTrue(failure.message!!.contains("docs"), "the message must name the directory: ${failure.message}")
    }

    /**
     * The same damage, repaired where repairing is allowed: a run's write path, not a browse. The
     * backend here refuses a write into a directory it does not have, which is what WebDAV and SFTP
     * do — a local folder would have created the parent on the way past and hidden the difference.
     */
    @Test
    fun aWriteRepairsTheMissingContentDirectoryWhenRepairIsAllowed() = runTest {
        vaultBackend.createDirectory("docs")
        val dirId = dirIdOf("docs")
        inner.delete(dirPathOf(dirId), recursive = true)

        val strict = StrictParentBackend(inner)
        val repairing = VaultBackend(strict, vault(), allowRepair = true)
        repairing.write("docs/notes.txt", "written anyway".encodeToByteArray())

        assertContentEquals("written anyway".encodeToByteArray(), repairing.read("docs/notes.txt"))
        assertTrue(inner.exists(dirPathOf(dirId)))
    }

    @Test
    fun aWriteDoesNotRepairWhenRepairIsNotAllowed() = runTest {
        vaultBackend.createDirectory("docs")
        val dirId = dirIdOf("docs")
        inner.delete(dirPathOf(dirId), recursive = true)

        val strict = StrictParentBackend(inner)
        assertFailsWith<BackendException> {
            VaultBackend(strict, vault()).write("docs/notes.txt", "written anyway".encodeToByteArray())
        }
        assertFalse(inner.exists(dirPathOf(dirId)))
    }

    /** A backend with no implicit `mkdirs` on a write, like every remote one. */
    private class StrictParentBackend(private val inner: NioLocalBackend) : Backend by inner {
        override suspend fun write(path: String, content: ByteArray) {
            val parent = Paths.parent(path)
            if (parent.isNotEmpty() && !inner.exists(parent)) {
                throw BackendException("no such directory: $parent")
            }
            inner.write(path, content)
        }
    }

    private suspend fun vault(): Vault = VaultManager.unlock(inner, crypto, "test-passphrase")

    private suspend fun nodePathOf(cleartextName: String): String {
        val vault = vault()
        val encrypted = vault.encryptName("", cleartextName) + Vault.FILE_SUFFIX
        return Paths.join(vault.dirPath(""), encrypted)
    }

    private suspend fun dirIdOf(cleartextName: String): String =
        inner.read(Paths.join(nodePathOf(cleartextName), Vault.DIR_FILE_NAME)).decodeToString()

    private suspend fun contentDirectoryOf(cleartextName: String): String =
        vault().dirPath(dirIdOf(cleartextName))

    private suspend fun dirPathOf(dirId: String): String = vault().dirPath(dirId)
}
