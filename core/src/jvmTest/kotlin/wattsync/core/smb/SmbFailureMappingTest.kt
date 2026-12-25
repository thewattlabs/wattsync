package wattsync.core.smb

import com.hierynomus.mserref.NtStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * smbj's statuses as the kinds the adapter and its tests agree on.
 *
 * This is the one part of the transport that can be measured without a server: `SMBApiException` carries the status, so
 * the table is asserted here rather than assumed, and a status this build does not recognise stays `OTHER` — fatal,
 * reported, and never guessed into "absent".
 */
class SmbFailureMappingTest {

    @Test
    fun absentPathsAreTheOnlyKindsTheEnginesTreatAsGone() {
        assertEquals(SmbFailureKind.OBJECT_NAME_NOT_FOUND, smbFailureKind(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND))
        assertEquals(SmbFailureKind.OBJECT_PATH_NOT_FOUND, smbFailureKind(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND))
    }

    @Test
    fun theRefusalsAPersonCanActOnKeepTheirOwnKind() {
        val expected = mapOf(
            NtStatus.STATUS_ACCESS_DENIED to SmbFailureKind.ACCESS_DENIED,
            NtStatus.STATUS_SHARING_VIOLATION to SmbFailureKind.SHARING_VIOLATION,
            NtStatus.STATUS_DELETE_PENDING to SmbFailureKind.DELETE_PENDING,
            NtStatus.STATUS_DIRECTORY_NOT_EMPTY to SmbFailureKind.DIRECTORY_NOT_EMPTY,
            NtStatus.STATUS_OBJECT_NAME_COLLISION to SmbFailureKind.OBJECT_NAME_COLLISION,
            NtStatus.STATUS_OBJECT_NAME_INVALID to SmbFailureKind.OBJECT_NAME_INVALID,
            NtStatus.STATUS_NOT_A_DIRECTORY to SmbFailureKind.NOT_A_DIRECTORY,
            NtStatus.STATUS_FILE_IS_A_DIRECTORY to SmbFailureKind.FILE_IS_A_DIRECTORY,
        )

        for ((status, kind) in expected) {
            assertEquals(kind, smbFailureKind(status), "${status.name} was mapped to the wrong kind")
        }
    }

    @Test
    fun theStatusesThatMeanTheSessionWentAwayAreTransport() {
        val transport = mapOf(
            NtStatus.STATUS_NETWORK_NAME_DELETED to SmbFailureKind.NETWORK_NAME_DELETED,
            NtStatus.STATUS_USER_SESSION_DELETED to SmbFailureKind.USER_SESSION_DELETED,
            NtStatus.STATUS_CONNECTION_RESET to SmbFailureKind.CONNECTION_LOST,
            NtStatus.STATUS_CONNECTION_DISCONNECTED to SmbFailureKind.CONNECTION_LOST,
        )

        for ((status, kind) in transport) {
            assertEquals(kind, smbFailureKind(status), "${status.name} was mapped to the wrong kind")
        }
    }

    @Test
    fun anUnknownStatusIsReportedRatherThanGuessed() {
        assertEquals(SmbFailureKind.OTHER, smbFailureKind(NtStatus.STATUS_NOT_SUPPORTED))
        assertEquals(SmbFailureKind.OTHER, smbFailureKind(null))
    }

    @Test
    fun parkingIsAttemptedOnlyWhereAServerIsKnownToRefuseAReplace() {
        assertTrue(refusesToReplace(SmbFailureKind.OBJECT_NAME_COLLISION))
        assertTrue(refusesToReplace(SmbFailureKind.ACCESS_DENIED))
        assertTrue(refusesToReplace(SmbFailureKind.SHARING_VIOLATION))
        assertFalse(refusesToReplace(SmbFailureKind.OBJECT_NAME_NOT_FOUND))
        assertFalse(refusesToReplace(SmbFailureKind.DIRECTORY_NOT_EMPTY))
    }
}
