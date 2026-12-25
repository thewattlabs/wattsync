package wattsync.core.smb

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.moveParkingExisting
import wattsync.core.spi.writeReplacing

/**
 * The smbj transport against a real share, opt-in.
 *
 * `SmbBackendConformanceTest` measures everything that can be decided without a socket. What it cannot measure is the
 * wire — whether `smbj` really replaces a file with one rename request, whether the park-and-move dance works against a
 * server that refuses, whether a status arrives as the kind this tree expects — and that needs a share.
 *
 * It runs when the environment names one and passes without one, which is a deliberate compromise: this repository has
 * no SMB server it can start, unlike MINA SSHD for SFTP and `com.sun.net.httpserver` for WebDAV, and a test that
 * silently covered nothing while claiming otherwise would be worse than one that says where it runs. Point it at a NAS
 * or a Samba container:
 *
 * ```
 * WATTSYNC_SMB_TEST_HOST=127.0.0.1 \
 * WATTSYNC_SMB_TEST_SHARE=wattsync \
 * WATTSYNC_SMB_TEST_USER=wattsync \
 * WATTSYNC_SMB_TEST_PASSWORD=secret \
 * ./gradlew :core:jvmTest --tests 'wattsync.core.smb.SmbjGatewayTest'
 * ```
 *
 * `WATTSYNC_SMB_TEST_PORT` defaults to 445, `WATTSYNC_SMB_TEST_DOMAIN` to empty, and
 * `WATTSYNC_SMB_TEST_SIGNING=false` narrows the dialects to SMB 2.x for a server that refuses signing.
 */
class SmbjGatewayTest {

    private val host: String? = System.getenv("WATTSYNC_SMB_TEST_HOST")
    private val share: String? = System.getenv("WATTSYNC_SMB_TEST_SHARE")
    private val user: String? = System.getenv("WATTSYNC_SMB_TEST_USER")
    private val password: String? = System.getenv("WATTSYNC_SMB_TEST_PASSWORD")

    @Test
    fun theTransportSatisfiesTheContractAgainstARealShare() = runTest {
        if (host == null || share == null || user == null || password == null) {
            println(
                "SmbjGatewayTest: no SMB share configured (WATTSYNC_SMB_TEST_HOST/SHARE/USER/PASSWORD), so the " +
                    "transport was not exercised here; the conformance run in SmbBackendConformanceTest covers " +
                    "everything above the wire",
            )
            return@runTest
        }
        val config = SmbConfig(
            host = host,
            rootPath = "/$share",
            username = user,
            password = password,
            domain = System.getenv("WATTSYNC_SMB_TEST_DOMAIN"),
            port = System.getenv("WATTSYNC_SMB_TEST_PORT")?.toIntOrNull() ?: 445,
            requireSigning = System.getenv("WATTSYNC_SMB_TEST_SIGNING") != "false",
        )
        val backend = SmbBackend(config, SmbjGateway(config))
        val folder = "wattsync-selftest-" + Random.nextLong().toULong().toString(16)
        try {
            backend.createDirectory(folder)

            backend.write("$folder/hello.txt", "hello".encodeToByteArray())
            assertContentEquals("hello".encodeToByteArray(), backend.read("$folder/hello.txt"))
            assertEquals(5L, backend.metadata("$folder/hello.txt").sizeBytes)
            assertEquals(listOf("$folder/hello.txt"), backend.list(folder).map { it.path })

            backend.writeReplacing("$folder/hello.txt", "replaced".encodeToByteArray())
            assertContentEquals("replaced".encodeToByteArray(), backend.read("$folder/hello.txt"))

            backend.write("$folder/parked-source.txt", "newest".encodeToByteArray())
            backend.moveParkingExisting("$folder/parked-source.txt", "$folder/hello.txt")
            assertContentEquals("newest".encodeToByteArray(), backend.read("$folder/hello.txt"))

            backend.move("$folder/hello.txt", "$folder/moved.txt")
            assertFailsWith<NotFoundException> { backend.metadata("$folder/hello.txt") }

            backend.delete(folder, recursive = true)
            assertFailsWith<NotFoundException> { backend.metadata(folder) }
        } finally {
            try {
                backend.delete(folder, recursive = true)
            } catch (cleanup: Exception) {
                // The probe above may already have deleted it; the folder is scratch either way.
            }
            backend.close()
        }
    }
}
