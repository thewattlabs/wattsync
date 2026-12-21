package wattsync.core.net

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * One policy for every HTTP backend: what is retryable, how long to wait, and how many requests may be in
 * flight. Everything here is injectable, which is what lets a four-attempt backoff be measured without
 * waiting for it.
 */
class HttpPolicyTest {

    private fun retryable(failure: Failure) = failure.isRetryable()

    @Test
    fun theStatusCodeThatMeanTryAgainAreTheTransientOnes() {
        for (code in listOf(408, 425, 429, 500, 502, 503, 504)) {
            assertTrue(retryable(Failure.Status(code)), "should be retryable: $code")
        }
        for (code in listOf(400, 401, 403, 404, 409, 412, 418, 501, 505)) {
            assertFalse(retryable(Failure.Status(code)), "should not be retryable: $code")
        }
        assertTrue(retryable(Failure.Transport()))
    }

    @Test
    fun backoffDoublesAndStopsAtTheCeiling() {
        val policy = RetryPolicy(initialDelay = 400.milliseconds, maxDelay = 30.seconds, jitter = 0.0)

        assertEquals(
            listOf(400L, 800L, 1_600L, 3_200L, 6_400L, 12_800L, 25_600L, 30_000L, 30_000L),
            (1..9).map { policy.delayMillis(it) },
        )
    }

    @Test
    fun jitterOnlyEverShortensTheWaitAndStaysInsideTheBand() {
        val policy = RetryPolicy(initialDelay = 400.milliseconds, maxDelay = 30.seconds, jitter = 0.5)
        val random = Random(11)

        val waits = (1..200).map { policy.jitteredDelayMillis(3, random) }

        val ceiling = policy.delayMillis(3)
        assertTrue(waits.all { it in (ceiling / 2)..ceiling }, "outside the band: ${waits.filter { it !in (ceiling / 2)..ceiling }}")
        assertTrue(waits.distinct().size > 1, "jitter did not spread the waits at all")
    }

    @Test
    fun noJitterMeansTheWaitIsExactlyTheBackoff() {
        val policy = RetryPolicy(initialDelay = 400.milliseconds, jitter = 0.0)

        assertEquals(listOf(400L, 400L, 400L), (1..3).map { policy.jitteredDelayMillis(1, Random(1)) })
    }

    @Test
    fun retryAfterIsHonouredInBothFormsTheSpecificationAllows() {
        val policy = RetryPolicy(maxDelay = 30.seconds)
        val now = 1_700_000_000_000L

        assertEquals(7.seconds, parseRetryAfter("7", now))
        assertEquals(7.seconds, parseRetryAfter("Tue, 14 Nov 2023 22:13:27 GMT", now))
        assertEquals(0.seconds, parseRetryAfter("Tue, 14 Nov 2023 22:13:20 GMT", now))
        assertEquals(0.seconds, parseRetryAfter("Tue, 14 Nov 2023 22:13:00 GMT", now))
        assertEquals(null, parseRetryAfter(null, now))
        assertEquals(null, parseRetryAfter("", now))
        assertEquals(null, parseRetryAfter("soon", now))
        assertEquals(null, parseRetryAfter("-3", now))

        assertEquals(7_000L, policy.honouringRetryAfter(7.seconds))
        assertEquals(30_000L, policy.honouringRetryAfter(1.seconds * 100))
        assertEquals(null, RetryPolicy(respectRetryAfter = false).honouringRetryAfter(7.seconds))
    }

    @Test
    fun aRetryAfterPastTheCeilingIsCappedRatherThanObeyed() {
        val policy = RetryPolicy(maxDelay = 5.seconds)

        assertEquals(5_000L, policy.honouringRetryAfter(60.seconds))
    }

    @Test
    fun theLastFailureIsRethrownUnchangedWhenTheAttemptsRunOut() {
        val policy = RetryPolicy(attempts = 3, jitter = 0.0)
        val thrown = RetryableHttpFailure(code = 503)
        val waits = mutableListOf<Long>()

        val failure = assertFailsWith<RetryableHttpFailure> {
            runBlocking {
                retrying(policy = policy, sleep = { waits += it }) { throw thrown }
            }
        }

        assertSame(thrown, failure)
        assertEquals(2, waits.size)
        assertEquals(listOf(400L, 800L), waits)
    }

    @Test
    fun anAnswerAboutTheRequestIsNotTriedAgain() {
        val policy = RetryPolicy(attempts = 4)
        var calls = 0

        assertFailsWith<RetryableHttpFailure> {
            runBlocking {
                retrying(policy = policy, sleep = { }) {
                    calls++
                    throw RetryableHttpFailure(code = 404)
                }
            }
        }

        assertEquals(1, calls)
    }

    @Test
    fun aRequestThatSucceedsOnALaterAttemptReturnsItsAnswer() {
        val policy = RetryPolicy(attempts = 4, jitter = 0.0)
        var calls = 0
        val attempts = mutableListOf<Attempt>()

        val answer = runBlocking {
            retrying(policy = policy, sleep = { }, onAttempt = { attempts += it }, host = "mail.proton.me") {
                calls++
                if (calls < 3) throw RetryableHttpFailure(code = 429)
                "done"
            }
        }

        assertEquals("done", answer)
        assertEquals(3, calls)
        assertEquals(listOf(2, 3), attempts.map { it.number })
        assertEquals(listOf(400L, 800L), attempts.map { it.delayMillis })
        assertEquals(setOf("mail.proton.me"), attempts.mapNotNull { it.host }.toSet())
        assertEquals(listOf(429, 429), attempts.map { (it.failure as Failure.Status).code })
    }

    @Test
    fun aRetryAfterFromTheServiceBecomesTheNextWait() {
        val policy = RetryPolicy(attempts = 3, maxDelay = 30.seconds, jitter = 0.0)
        val waits = mutableListOf<Long>()
        var calls = 0

        runBlocking {
            retrying(policy = policy, sleep = { waits += it }) {
                calls++
                if (calls == 1) throw RetryableHttpFailure(code = 429, retryAfter = 3.seconds)
                if (calls == 2) throw RetryableHttpFailure(code = 503)
                "ok"
            }
        }

        assertEquals(listOf(3_000L, 800L), waits)
    }

    @Test
    fun aTransportFailureIsAlsoWorthRepeating() {
        val policy = RetryPolicy(attempts = 3, jitter = 0.0)
        var calls = 0
        val waits = mutableListOf<Long>()

        val answer = runBlocking {
            retrying(policy = policy, sleep = { waits += it }) {
                calls++
                if (calls == 1) throw java.io.IOException("the connection dropped")
                "ok"
            }
        }

        assertEquals("ok", answer)
        assertEquals(listOf(400L), waits)
    }

    private class SftpLikeException(val worthRepeating: Boolean) : Exception("sftp")

    private val sftpClassifier = FailureClassifier { failure ->
        when {
            failure is SftpLikeException && !failure.worthRepeating -> Failure.Fatal(failure)
            else -> Failure.Transport(failure)
        }
    }

    @Test
    fun aProtocolWithNoStatusCodesBringsItsOwnClassifier() {
        var calls = 0
        val waits = mutableListOf<Long>()

        assertFailsWith<SftpLikeException> {
            runBlocking {
                retrying(
                    policy = RetryPolicy(attempts = 4, jitter = 0.0),
                    sleep = { waits += it },
                    classify = sftpClassifier,
                ) {
                    calls++
                    throw SftpLikeException(worthRepeating = false)
                }
            }
        }

        assertEquals(1, calls, "a failure the classifier called fatal was repeated anyway")
        assertTrue(waits.isEmpty(), "a fatal failure waited before giving up")
    }

    @Test
    fun aTransientFailureFromAProtocolWithoutStatusCodesIsRepeated() {
        var calls = 0
        val waits = mutableListOf<Long>()

        val answer = runBlocking {
            retrying(
                policy = RetryPolicy(attempts = 3, jitter = 0.0),
                sleep = { waits += it },
                classify = sftpClassifier,
            ) {
                calls++
                if (calls < 3) throw SftpLikeException(worthRepeating = true)
                "done"
            }
        }

        assertEquals("done", answer)
        assertEquals(listOf(400L, 800L), waits)
    }

    @Test
    fun aFatalFailureIsNeverRetryableAndNeedsNoStatusCode() {
        assertFalse(Failure.Fatal().isRetryable())
        assertFalse(Failure.Fatal(RuntimeException("access denied")).isRetryable())
    }

    @Test
    fun theLimiterNeverLetsMoreThanItsPermitsThroughAtOnce() {
        val limiter = ConcurrencyLimiter(2)
        var inFlight = 0
        var peak = 0

        runBlocking {
            coroutineScope {
                (1..12).map {
                    async {
                        limiter.withPermit {
                            inFlight++
                            peak = maxOf(peak, inFlight)
                            yield()
                            inFlight--
                            1
                        }
                    }
                }.awaitAll()
            }
        }

        assertEquals(2, peak)
        assertEquals(0, inFlight)
    }

    @Test
    fun aCancelledRequestGivesItsPermitBack() {
        val limiter = ConcurrencyLimiter(1)
        val holding = CompletableDeferred<Unit>()
        val blockedOnPermit = CompletableDeferred<Unit>()

        runBlocking {
            coroutineScope {
                val first = launch {
                    limiter.withPermit { holding.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                }
                holding.await()

                val second = launch {
                    blockedOnPermit.complete(Unit)
                    limiter.withPermit { Unit }
                }
                blockedOnPermit.await()
                first.cancel()

                second.join()
                assertTrue(second.isCompleted)

                limiter.withPermit { }
            }
        }
    }

    @Test
    fun aPolicyThatCannotBeUsedIsRefusedAtConstruction() {
        assertFailsWith<IllegalArgumentException> { RetryPolicy(attempts = 0) }
        assertFailsWith<IllegalArgumentException> { RetryPolicy(jitter = -0.1) }
        assertFailsWith<IllegalArgumentException> { RetryPolicy(jitter = 1.5) }
        assertFailsWith<IllegalArgumentException> { RetryPolicy(initialDelay = 1.seconds, maxDelay = 1.milliseconds) }
        assertFailsWith<IllegalArgumentException> { RetryPolicy(initialDelay = Duration.ZERO - 1.milliseconds) }
        assertFailsWith<IllegalArgumentException> { ConcurrencyLimiter(0) }
    }

    @Test
    fun theWaitIsWhateverTheInjectedClockReportsRatherThanTheWallClock() {
        val policy = RetryPolicy(attempts = 2, jitter = 0.0)
        val slept = mutableListOf<Long>()

        assertFailsWith<RetryableHttpFailure> {
            runBlocking {
                retrying(policy = policy, sleep = { slept += it }) { throw RetryableHttpFailure(code = 500) }
            }
        }

        assertEquals(listOf(400L), slept)
    }

    @Test
    fun aCivilDateCountsDaysFromTheEpochAsTheCalendarSays() {
        assertEquals(0L, daysFromCivil(1970, 1, 1))
        assertEquals(19_723L, daysFromCivil(2024, 1, 1))
        assertEquals(11_016L, daysFromCivil(2000, 2, 29))
        assertEquals(-1L, daysFromCivil(1969, 12, 31))
    }
}
