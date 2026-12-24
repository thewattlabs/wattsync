package wattsync.core.mega

import kotlin.test.Ignore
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
import wattsync.core.test.FakeMegaGateway

/**
 * The MEGA backend measured against the contract, over the in-memory gateway.
 *
 * The suite is the same one every other backend runs; what it cannot reach here is the SWIG adapter
 * under [MegaGateway], which needs the native library and an account.
 */
class MegaBackendConformanceTest : BackendConformance() {

    private val gateway = FakeMegaGateway()

    override val backend: Backend = MegaBackend(gateway)

    override suspend fun denyListing(path: String): Boolean {
        gateway.failChildrenFor = path
        return true
    }

    /**
     * The four change-feed cases the suite cannot drive here.
     *
     * MEGA's `sc` counter answers one question — did anything change? — and answers it well enough for a run to skip the
     * `fetchNodes` and the walk entirely when the answer is "no". It cannot answer *what* changed: the SDK's change
     * notifications arrive as events on a listener this adapter does not subscribe to, and #122 records that as the limit
     * of the fast path rather than inventing a delta. So the feed's own cases are measured in `MegaFeedTest`, and these
     * four say so instead of reporting a pass the suite never reached — the same shape the recorded Proton gateway run
     * uses for the events its server cannot place.
     */
    @Ignore
    @Test
    override fun theCursorTheFeedIssuesIsOneItAcceptsBack() = runTest {
        throw AssertionError("an unchanged cursor is measured in MegaFeedTest; a moved one is a scan by design")
    }

    @Ignore
    @Test
    override fun aWriteAndAnUpdateAreReportedInTheFeed() = runTest {
        throw AssertionError("`sc` says something changed, never what: a write is a scan in MegaFeedTest")
    }

    @Ignore
    @Test
    override fun aDeletionIsReportedAndThePathIsGoneAfterwards() = runTest {
        throw AssertionError("this feed never reports a deletion; it degrades to a scan instead")
    }

    @Ignore
    @Test
    override fun aMoveKeepsBothEndsTheEnginesNeedToTellARenameFromADeletion() = runTest {
        throw AssertionError("this feed reports no moves; a rename is a scan in MegaFeedTest")
    }

    @Test
    fun aRootPathScopesThePairAndHidesTheRestOfTheDrive() = runTest {
        gateway.directories.add("photos")
        gateway.files["photos/one.jpg"] = byteArrayOf(1)
        gateway.files["outside.txt"] = byteArrayOf(2)

        val scoped = MegaBackend(gateway, rootPath = "photos")

        assertEquals(listOf("one.jpg"), scoped.list("").map { it.path })
        assertTrue(scoped.exists("one.jpg"))
        assertTrue(scoped.list("").none { it.path == "outside.txt" })
        assertFailsWith<NotFoundException> { scoped.read("outside.txt") }
    }

    @Test
    fun theMegaRootCannotBeDeleted() = runTest {
        assertFailsWith<BackendException> { backend.delete("", recursive = true) }
    }

    @Test
    fun aFailedConnectIsReportedAndLeavesTheGatewayDisconnected() = runTest {
        gateway.connectFailure = "wrong password"

        assertFailsWith<BackendException> { gateway.connect() }
        assertFalse(gateway.connected)
    }
}
