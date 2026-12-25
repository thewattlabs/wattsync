package wattsync.core.smb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import wattsync.core.net.isRetryable
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ValidationException
import wattsync.core.test.FakeSmbGateway

/**
 * What `SmbBackend` promises above the SPI: staging, the parked copy and its repair, the confined root, refusals, and
 * the retry gates that decide what a second attempt may do.
 */
class SmbBackendTest {

    private val waits = mutableListOf<Long>()

    private fun backend(
        gateway: FakeSmbGateway = FakeSmbGateway(),
        rootPath: String = "/share",
        attempts: Int = 2,
    ) = SmbBackend(
        config = SmbConfig(
            host = "fileserver.local",
            rootPath = rootPath,
            username = "wattsy",
            password = "not-a-real-password",
        ),
        gateway = gateway,
        retry = wattsync.core.net.RetryPolicy(attempts = attempts, jitter = 0.0),
        retrySleep = { waits.add(it) },
    )

    @Test
    fun aWriteIntoANewFolderCreatesTheParentsAndLeavesNoScratchFile() = runTest {
        val gateway = FakeSmbGateway()
        val smb = backend(gateway)

        smb.write("photos/2024/holiday.jpg", "jpeg".encodeToByteArray())

        assertContentOf("jpeg", gateway.contentOf("photos/2024/holiday.jpg"))
        assertEquals(emptyList(), gateway.leftovers())
        assertEquals(
            1,
            gateway.operations.count { it.startsWith("write") },
            "a write that works must not be attempted twice",
        )
    }

    @Test
    fun aReplaceUsesOneRequestWhenTheServerCanReplace() = runTest {
        val gateway = FakeSmbGateway()
        val smb = backend(gateway)
        smb.write("notes.txt", "old".encodeToByteArray())

        smb.write("notes.txt", "new".encodeToByteArray())

        assertContentOf("new", gateway.contentOf("notes.txt"))
        assertEquals(emptyList(), gateway.leftovers())
        assertFalse(
            gateway.operations.any { it.startsWith("rename") && it.contains("-> notes.txt.wattsync-parked") },
            "a server that replaces in one request must not be made to park anything: ${gateway.operations}",
        )
    }

    @Test
    fun aServerThatRefusesToReplaceGetsTheParkAndMoveInstead() = runTest {
        val gateway = FakeSmbGateway().apply { refuseReplace = true }
        val smb = backend(gateway)
        smb.write("notes.txt", "old".encodeToByteArray())

        smb.write("notes.txt", "new".encodeToByteArray())

        assertContentOf("new", gateway.contentOf("notes.txt"))
        assertEquals(emptyList(), gateway.leftovers(), "the parked copy has to be deleted once the new one is in place")
        assertTrue(
            gateway.operations.contains("rename notes.txt -> notes.txt.wattsync-parked"),
            "the previous version was not parked before the move: ${gateway.operations}",
        )
    }

    @Test
    fun aParkedCopyFromACrashIsPutBackBeforeAnythingElseHappens() = runTest {
        val gateway = FakeSmbGateway().apply {
            refuseReplace = true
            put("report.txt.wattsync-parked", "the only copy".encodeToByteArray())
            failNext(SmbTransportException("dropped"), operation = "rename", times = 1)
        }
        val smb = backend(gateway)

        smb.write("report.txt", "new".encodeToByteArray())

        assertContentOf("new", gateway.contentOf("report.txt"))
        assertEquals(emptyList(), gateway.leftovers())
        assertTrue(
            gateway.operations.contains("rename report.txt.wattsync-parked -> report.txt"),
            "a crash between park and move leaves the newest file under a scratch name, and it has to come back: " +
                "${gateway.operations}",
        )
    }

    @Test
    fun aDroppedConnectionDuringAWriteIsRetriedOnceAndLeavesNothingBehind() = runTest {
        val gateway = FakeSmbGateway().apply {
            failNext(SmbTransportException("connection reset"), operation = "rename", times = 1)
        }
        val smb = backend(gateway)

        smb.write("keep.txt", "content".encodeToByteArray())

        assertContentOf("content", gateway.contentOf("keep.txt"))
        assertEquals(emptyList(), gateway.leftovers())
        assertEquals(2, gateway.operations.count { it.startsWith("write") }, "the write was not retried exactly once")
    }

    @Test
    fun aDroppedConnectionDuringAMoveIsReportedInsteadOfRepeated() = runTest {
        val gateway = FakeSmbGateway().apply {
            put("source.txt", "content".encodeToByteArray())
            failNext(SmbTransportException("connection reset"), operation = "rename", times = 5)
        }
        val smb = backend(gateway)

        val failure = assertFailsWith<BackendException> { smb.move("source.txt", "target.txt") }

        assertTrue(failure.message!!.contains("dropped"), failure.message)
        assertEquals(
            1,
            gateway.operations.count { it.startsWith("rename") },
            "a rename whose answer was lost may have happened; repeating it invents a second outcome",
        )
    }

    @Test
    fun aMoveThatNeverLeftTheMachineIsRetried() = runTest {
        val gateway = FakeSmbGateway().apply {
            put("source.txt", "content".encodeToByteArray())
            failNext(SmbNotConnectedException("no connection to fileserver.local"), operation = "stat", times = 1)
        }
        val smb = backend(gateway)

        smb.move("source.txt", "target.txt")

        assertContentOf("content", gateway.contentOf("target.txt"))
        assertFalse(gateway.exists("source.txt"))
        assertEquals(2, gateway.operations.count { it == "stat source.txt" }, gateway.operations.toString())
    }

    @Test
    fun aSharingViolationNamesTheFileAndIsNotRepeated() = runTest {
        val gateway = FakeSmbGateway().apply {
            put("busy.txt", "content".encodeToByteArray())
            failNext(SmbApiException(SmbFailureKind.SHARING_VIOLATION, "busy.txt is in use"), operation = "read")
        }
        val smb = backend(gateway)

        val failure = assertFailsWith<BackendException> { smb.read("busy.txt") }

        assertTrue(failure.message!!.contains("open in another program"), failure.message)
        assertEquals(1, gateway.operations.count { it.startsWith("read") }, "an answer about the request was repeated")
    }

    @Test
    fun anAbsentPathIsNotFoundAndAnAbsentDeleteIsANoOp() = runTest {
        val gateway = FakeSmbGateway()
        val smb = backend(gateway)

        assertFailsWith<NotFoundException> { smb.metadata("gone.txt") }
        assertFailsWith<NotFoundException> { smb.read("gone.txt") }
        smb.delete("gone.txt", recursive = false)
        smb.delete("gone-folder", recursive = true)
    }

    @Test
    fun deletingAFullFolderWithoutRecursionIsRefusedAndKeepsTheFiles() = runTest {
        val gateway = FakeSmbGateway().apply { put("full/keep.txt", "kept".encodeToByteArray()) }
        val smb = backend(gateway)

        assertFailsWith<BackendException> { smb.delete("full", recursive = false) }

        assertTrue(gateway.exists("full/keep.txt"))
    }

    @Test
    fun creatingADirectoryThatIsAlreadyThereIsSuccess() = runTest {
        val gateway = FakeSmbGateway()
        val smb = backend(gateway)

        smb.createDirectory("photos/2024")
        smb.createDirectory("photos/2024")

        assertTrue(gateway.exists("photos/2024"))
    }

    @Test
    fun theConfiguredFolderIsTheRootAndEverythingBelowItIsRelative() = runTest {
        val gateway = FakeSmbGateway().apply {
            mkdirs("photos/2024")
            put("photos/2024/holiday.jpg", "jpeg".encodeToByteArray())
            put("elsewhere/other.jpg", "other".encodeToByteArray())
        }
        val smb = backend(gateway, rootPath = "/share/photos")

        assertEquals(listOf("2024", "2024/holiday.jpg"), smb.list("").map { it.path }.sorted())
        assertContentOf("jpeg", smb.read("2024/holiday.jpg"))
    }

    @Test
    fun aSymlinkIsNotFollowedAndIsRefusedByName() = runTest {
        val gateway = FakeSmbGateway().apply {
            put("real.txt", "content".encodeToByteArray())
            putReparsePoint("link")
        }
        val smb = backend(gateway)

        assertEquals(listOf("real.txt"), smb.list("").map { it.path })
        assertFailsWith<BackendException> { smb.metadata("link") }
        assertFalse(
            runCatching { smb.list("link") }.isSuccess,
            "a reparse point must not be listed as a folder",
        )
    }

    @Test
    fun aNameAnSmbServerCannotStoreIsRefusedBeforeTheRequest() = runTest {
        val gateway = FakeSmbGateway()
        val smb = backend(gateway)

        assertFailsWith<ValidationException> { smb.write("CON.txt", "x".encodeToByteArray()) }
        assertFailsWith<ValidationException> { smb.write("report.", "x".encodeToByteArray()) }
        assertFailsWith<ValidationException> { smb.write("what?.txt", "x".encodeToByteArray()) }
        assertEquals(emptyList(), gateway.operations, "a refused name must not reach the share")
    }

    @Test
    fun aMissingNameIsAConfigErrorRatherThanAShareName() {
        val failure = assertFailsWith<ValidationException> {
            SmbConfig(host = "fileserver.local", rootPath = "/", username = "wattsy", password = "x")
        }

        assertTrue(failure.message!!.contains("share"), failure.message)
    }

    @Test
    fun anEncryptedShareWithoutSigningDescribesNothingAServerCanHonour() {
        assertFailsWith<ValidationException> {
            SmbConfig(
                host = "fileserver.local",
                rootPath = "/share",
                username = "wattsy",
                password = "x",
                requireSigning = false,
                requireEncryption = true,
            )
        }
    }

    @Test
    fun theShareAndTheFolderAreSplitOffTheConfiguredRoot() {
        val config = SmbConfig(
            host = "fileserver.local",
            rootPath = "/photos/2024/spring",
            username = "wattsy",
            password = "x",
        )

        assertEquals("photos", config.share)
        assertEquals("2024/spring", config.folder)
        assertFalse(config.toString().contains("x"), "the configuration's toString must not carry the password")
    }

    @Test
    fun closingTheBackendClosesTheTransport() = runTest {
        val gateway = FakeSmbGateway()
        val smb = backend(gateway)

        smb.close()

        assertEquals(1, gateway.closeCount)
    }

    private fun assertContentOf(expected: String, actual: ByteArray?) {
        assertEquals(expected, actual?.decodeToString())
    }
}
