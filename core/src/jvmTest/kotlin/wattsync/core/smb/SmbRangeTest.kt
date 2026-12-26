package wattsync.core.smb

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.state.DigestRecord
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.PairSide
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.VerifyEngine
import wattsync.core.test.FakeSmbGateway

/**
 * A ranged read on SMB, which is what makes `SAMPLE` a sample rather than a download.
 *
 * The depth only earns its name if the share serves the bytes from an offset in one request, so these tests assert both
 * the bytes that came back and the operations the gateway was asked for.
 */
class SmbRangeTest {

    private val hasher = MessageDigestHasher()
    private val gateway = FakeSmbGateway()
    private val backend = SmbBackend(SmbBackendConformanceTest.config(), gateway)

    private fun pair() = SyncPair(
        id = "pair-smb",
        name = "SMB",
        source = EndpointRef(BackendType.LOCAL, "local", "source", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.SMB, "smb", "target", SideEncryption.PLAIN),
        mode = SyncMode.BACKUP,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.PROPAGATE,
        schedule = null,
        allowMassDeletion = true,
        createdAt = Clock.System.now(),
    )

    @Test
    fun theOffsetIsHonoured(): Unit = runBlocking {
        val content = ByteArray(10) { it.toByte() }
        backend.write("file.bin", content)

        assertContentEquals(content.copyOfRange(4, 7), backend.readRange("file.bin", 4, 3))

        assertEquals(
            listOf("readRange file.bin"),
            gateway.operations.filter { it.startsWith("readRange") },
            "a ranged read is one request at an offset, not a download of the file",
        )
        assertEquals(0, gateway.operations.count { it.startsWith("read ") }, "the whole file was never fetched")
    }

    @Test
    fun aReadPastTheEndAnswersShort(): Unit = runBlocking {
        backend.write("file.bin", ByteArray(10) { it.toByte() })

        assertContentEquals(ByteArray(2) { (it + 8).toByte() }, backend.readRange("file.bin", 8, 100))
        assertContentEquals(ByteArray(0), backend.readRange("file.bin", 10, 100))
    }

    @Test
    fun anAbsentPathIsNotAnEmptyFile(): Unit = runBlocking {
        assertFailsWith<NotFoundException> { backend.readRange("missing.bin", 0, 10) }
    }

    @Test
    fun aFolderIsRefusedRatherThanRead(): Unit = runBlocking {
        backend.createDirectory("folder")

        assertFailsWith<BackendException> { backend.readRange("folder", 0, 10) }
        assertEquals(
            0,
            gateway.operations.count { it.startsWith("readRange") },
            "a folder is refused before any bytes are asked for",
        )
    }

    @Test
    fun aReparsePointIsRefusedRatherThanFollowed(): Unit = runBlocking {
        gateway.putReparsePoint("link")

        assertFailsWith<BackendException> { backend.readRange("link", 0, 10) }
    }

    @Test
    fun aSampleReadsTheEndsAndNothingElse(): Unit = runBlocking {
        val content = ByteArray(64 * 1024) { (it % 251).toByte() }
        backend.write("big.bin", content)
        val head = content.copyOfRange(0, VerifyEngine.SAMPLE_BYTES)
        val tail = content.copyOfRange(content.size - VerifyEngine.SAMPLE_BYTES, content.size)

        val manifests = InMemoryDigestManifestStore()
        manifests.record(
            "pair-smb",
            PairSide.TARGET,
            "big.bin",
            DigestRecord(
                sha256 = hasher.sha256Hex(content),
                sizeBytes = content.size.toLong(),
                modifiedAtEpochMillis = null,
                recordedAtEpochMillis = 0,
                headSha256 = hasher.sha256Hex(head),
                tailSha256 = hasher.sha256Hex(tail),
            ),
        )
        gateway.operations.clear()

        val summary = VerifyEngine(hasher, manifests, InMemoryTransferLogStore())
            .run(pair(), backend, backend, IntegrityDepth.SAMPLE)

        assertEquals(1, summary.matched)
        assertEquals(0, summary.differences)
        assertEquals(2L * VerifyEngine.SAMPLE_BYTES, summary.bytesRead)
        assertEquals(
            2,
            gateway.operations.count { it.startsWith("readRange ") },
            "the sample reads the two ends, and nothing in the middle",
        )
        assertEquals(0, gateway.operations.count { it.startsWith("read ") }, "the file was never fetched whole")
    }

    @Test
    fun aDamagedHeaderIsReportedWithoutReadingTheWholeFile(): Unit = runBlocking {
        val content = ByteArray(64 * 1024) { (it % 251).toByte() }
        backend.write("big.bin", content)
        val manifests = InMemoryDigestManifestStore()
        manifests.record(
            "pair-smb",
            PairSide.TARGET,
            "big.bin",
            DigestRecord(
                sha256 = hasher.sha256Hex(content),
                sizeBytes = content.size.toLong(),
                modifiedAtEpochMillis = null,
                recordedAtEpochMillis = 0,
                headSha256 = hasher.sha256Hex(content.copyOfRange(0, VerifyEngine.SAMPLE_BYTES)),
                tailSha256 = hasher.sha256Hex(content.copyOfRange(content.size - VerifyEngine.SAMPLE_BYTES, content.size)),
            ),
        )

        val damaged = content.copyOf()
        damaged[0] = (damaged[0] + 1).toByte()
        backend.write("big.bin", damaged)
        gateway.operations.clear()

        val summary = VerifyEngine(hasher, manifests, InMemoryTransferLogStore())
            .run(pair(), backend, backend, IntegrityDepth.SAMPLE)

        assertEquals(1, summary.mismatched)
        assertEquals(VerifyEngine.SAMPLE_BYTES.toLong(), summary.bytesRead, "the first end settled it")
    }
}
