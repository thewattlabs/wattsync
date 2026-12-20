package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.exists
import wattsync.core.test.FakeProtonDriveGateway

/**
 * The Proton Drive backend measured against the contract, over the in-memory gateway.
 *
 * The suite is the same one every other backend runs; what it cannot reach here is the SDK-backed
 * adapter under [ProtonDriveGateway], which needs the Proton Drive SDK and an account.
 */
class ProtonDriveBackendConformanceTest : BackendConformance() {

    private val gateway = FakeProtonDriveGateway()

    override val backend: Backend = ProtonDriveBackend(gateway)

    override suspend fun denyListing(path: String): Boolean {
        gateway.failChildrenFor = path
        return true
    }

    @Test
    fun aRootPathScopesThePairAndHidesTheRestOfTheDrive() = runTest {
        gateway.directories.add("photos")
        gateway.files["photos/one.jpg"] = byteArrayOf(1)
        gateway.files["outside.txt"] = byteArrayOf(2)

        val scoped = ProtonDriveBackend(gateway, rootPath = "photos")

        assertEquals(listOf("one.jpg"), scoped.list("").map { it.path })
        assertTrue(scoped.exists("one.jpg"))
        assertTrue(scoped.list("").none { it.path == "outside.txt" })
        assertFailsWith<NotFoundException> { scoped.read("outside.txt") }
    }

    @Test
    fun theProtonDriveRootCannotBeDeleted() = runTest {
        assertFailsWith<BackendException> { backend.delete("", recursive = true) }
    }

    @Test
    fun aFailedConnectIsReportedAndLeavesTheGatewayDisconnected() = runTest {
        gateway.connectFailure = "wrong password"

        assertFailsWith<BackendException> { gateway.connect() }
        assertFalse(gateway.connected)
    }
}
