package wattsync.core.smb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import wattsync.core.net.Failure
import wattsync.core.net.isRetryable
import wattsync.core.spi.NotFoundException

/**
 * The retry table, one row at a time.
 *
 * The point of pinning it here rather than in prose is that the two classifiers disagree on purpose: everything a read
 * may repeat, a `move` may not, because a rename whose answer was lost has already happened.
 */
class SmbFailuresTest {

    private fun classifyRepeatable(failure: Throwable): Failure = SmbFailures.repeatable.classify(failure)

    private fun classifyBeforeRequest(failure: Throwable): Failure = SmbFailures.beforeRequest.classify(failure)

    @Test
    fun aLostAnswerAndADeadlineAreTransportForEveryOperation() {
        assertTrue(classifyRepeatable(SmbTransportException("reset")).isRetryable())
        assertTrue(classifyRepeatable(SmbCallTimedOutException("deadline")).isRetryable())
        assertTrue(classifyRepeatable(SmbNotConnectedException("no route")).isRetryable())
    }

    @Test
    fun onlyAFailureThatNeverLeftTheMachineIsRepeatedForAMove() {
        assertTrue(classifyBeforeRequest(SmbNotConnectedException("no route")).isRetryable())

        assertFalse(classifyBeforeRequest(SmbTransportException("reset")).isRetryable())
        assertFalse(classifyBeforeRequest(SmbCallTimedOutException("deadline")).isRetryable())
        assertFalse(classifyBeforeRequest(SmbApiException(SmbFailureKind.ACCESS_DENIED, "denied")).isRetryable())
        assertFalse(classifyBeforeRequest(NotFoundException("gone")).isRetryable())
    }

    @Test
    fun aSessionThatWentAwayIsWorthReconnectingFor() {
        for (kind in listOf(
            SmbFailureKind.NETWORK_NAME_DELETED,
            SmbFailureKind.USER_SESSION_DELETED,
            SmbFailureKind.CONNECTION_LOST,
        )) {
            assertTrue(
                classifyRepeatable(SmbApiException(kind, "the share went away")).isRetryable(),
                "$kind is a transport failure and was not retried",
            )
        }
    }

    @Test
    fun anAnswerAboutTheRequestIsNeverRepeated() {
        for (kind in SmbFailureKind.entries - setOf(
            SmbFailureKind.NETWORK_NAME_DELETED,
            SmbFailureKind.USER_SESSION_DELETED,
            SmbFailureKind.CONNECTION_LOST,
        )) {
            assertFalse(
                classifyRepeatable(SmbApiException(kind, "an answer")).isRetryable(),
                "$kind is an answer about the request and was repeated",
            )
        }
    }

    @Test
    fun anExceptionFromNowhereIsFatalRatherThanRetried() {
        assertFalse(classifyRepeatable(IllegalStateException("a bug")).isRetryable())
        assertEquals(Failure.Fatal::class, classifyRepeatable(IllegalStateException("a bug"))::class)
    }
}
