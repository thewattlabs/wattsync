package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The names this app reserves for its own scratch work, in every shape a backend writes them.
 *
 * The engines use the answer to decide what a run may touch, so a shape missing here is a scratch file
 * that gets synced as if the user had made it — which is why the SFTP upload's suffix form is pinned
 * beside the prefix form the engines use.
 */
class SyncPathsTest {

    @Test
    fun everyShapeOfOwnScratchNameIsASystemPath() {
        assertTrue(SyncPaths.isSystemPath(".wattsync-tmp-report.txt"))
        assertTrue(SyncPaths.isSystemPath("photos/report.txt.wattsync-tmp-0123456789abcdef"))
        assertTrue(SyncPaths.isSystemPath("photos/report.txt.wattsync-parked"))
        assertTrue(SyncPaths.isSystemPath("photos/report.txt.wattsync-staged"))
        assertTrue(SyncPaths.isSystemPath(".wattsync-versions/1/report.txt"))
    }

    @Test
    fun anOrdinaryPathIsNotASystemPath() {
        assertFalse(SyncPaths.isSystemPath("photos/report.txt"))
        assertFalse(SyncPaths.isSystemPath("photos/wattsync-tmp-report.txt"))
        assertFalse(SyncPaths.isSystemPath(""))
    }
}
