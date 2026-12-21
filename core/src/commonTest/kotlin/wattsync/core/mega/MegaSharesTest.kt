package wattsync.core.mega

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.test.FakeMegaGateway

/**
 * Folders other MEGA accounts share into this one, over the in-memory gateway.
 *
 * What an account shares in is addressed as `in-shares/<owner>/<folder>`; reads through that address
 * behave like any other path, and mutations are refused rather than aimed at somebody else's files.
 * The real adapter's half of this — reaching the share roots through `MegaApi::getInShares` — is the
 * part only an account can prove.
 */
class MegaSharesTest {

    private val gateway = FakeMegaGateway()
    private val owner = "alice@example.com"

    @Test
    fun aPairRootedInAShareReadsIt() = runTest {
        gateway.files["mine.txt"] = byteArrayOf(1)
        val address = gateway.share(owner, "Photos", mapOf("cat.jpg" to "meow"))

        val backend = MegaBackend(gateway, rootPath = address)

        assertEquals(listOf("cat.jpg"), backend.list("").map { it.path })
        assertEquals("meow", backend.read("cat.jpg").decodeToString())
        assertTrue(backend.metadata("cat.jpg").modifiedAtEpochMillis != null)
    }

    @Test
    fun aFileInAShareReadsFromTheAccountRoot() = runTest {
        val address = gateway.share(owner, "Photos", mapOf("cat.jpg" to "meow"))

        assertEquals("meow", MegaBackend(gateway).read("$address/cat.jpg").decodeToString())
    }

    @Test
    fun theAccountRootListingDoesNotShowShares() = runTest {
        gateway.files["mine.txt"] = byteArrayOf(1)
        gateway.share(owner, "Photos", mapOf("cat.jpg" to "meow"))

        assertEquals(listOf("mine.txt"), MegaBackend(gateway).list("").map { it.path })
    }

    @Test
    fun aWriteIntoAShareIsRefusedAndChangesNothing() = runTest {
        val address = gateway.share(owner, "Photos")
        val backend = MegaBackend(gateway)

        val failure = assertFailsWith<BackendException> {
            backend.write("$address/new.txt", byteArrayOf(1))
        }

        assertTrue(failure.message.orEmpty().contains(owner), failure.message.orEmpty())
        assertFalse(gateway.files.containsKey("$address/new.txt"))
    }

    @Test
    fun aDeleteInsideAShareIsRefused() = runTest {
        val address = gateway.share(owner, "Photos", mapOf("cat.jpg" to "meow"))

        assertFailsWith<BackendException> { MegaBackend(gateway).delete("$address/cat.jpg", recursive = false) }
        assertTrue(gateway.files.containsKey("$address/cat.jpg"))
    }

    @Test
    fun aMoveIntoAShareIsRefused() = runTest {
        gateway.files["mine.txt"] = byteArrayOf(1)
        val address = gateway.share(owner, "Photos")

        assertFailsWith<BackendException> {
            MegaBackend(gateway).move("mine.txt", "$address/mine.txt")
        }
        assertTrue(gateway.files.containsKey("mine.txt"))
    }

    @Test
    fun creatingAFolderInsideAShareIsRefused() = runTest {
        val address = gateway.share(owner, "Photos")

        assertFailsWith<BackendException> { MegaBackend(gateway).createDirectory("$address/2024") }
        assertFalse(gateway.directories.contains("$address/2024"))
    }

    @Test
    fun aMutationUnderAShareThatIsNoLongerMountedIsRefused() = runTest {
        val address = gateway.share(owner, "Photos")
        gateway.shares.clear()

        assertFailsWith<BackendException> { MegaBackend(gateway).write("$address/new.txt", byteArrayOf(1)) }
        assertFalse(gateway.directories.contains("in-shares"))
        assertFalse(gateway.files.containsKey("$address/new.txt"))
    }

    @Test
    fun aRevokedShareIsAbsentRatherThanAnEmptyFolder() = runTest {
        val address = gateway.share(owner, "Photos", mapOf("cat.jpg" to "meow"))
        val backend = MegaBackend(gateway, rootPath = address)
        gateway.shares.clear()

        assertFailsWith<NotFoundException> { backend.list("") }
    }
}
