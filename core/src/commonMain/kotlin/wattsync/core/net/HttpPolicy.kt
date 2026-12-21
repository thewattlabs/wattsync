package wattsync.core.net

import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * How often, and how patiently, a failed request is tried again.
 *
 * Proton's operational rules are the reason this exists rather than a per-backend habit: a third-party
 * client that does not back off, and that fans out without a limit, gets rate-limited — and the limit is
 * per session and per user, shared with Proton's own first-party clients, so being greedy costs the
 * account's other clients their quota too. The same rules apply to every HTTP backend here, which is why
 * this lives in `core` and not in a Proton adapter.
 *
 * The shape is deliberately plain: attempts, a first delay, a ceiling, and jitter. Jitter is not
 * decoration — a fleet of clients that all back off by exactly 400 ms hits the service in step, which is
 * the load pattern the backoff was meant to avoid.
 */
data class RetryPolicy(
    val attempts: Int = 4,
    val initialDelay: Duration = 400.milliseconds,
    val maxDelay: Duration = 30.seconds,
    val jitter: Double = 0.5,
    val respectRetryAfter: Boolean = true,
) {
    init {
        require(attempts >= 1) { "a request needs at least one attempt" }
        require(!initialDelay.isNegative()) { "retry delays must not be negative" }
        require(maxDelay >= initialDelay) { "the longest retry delay must not be shorter than the first" }
        require(jitter >= 0.0 && jitter <= 1.0) { "jitter is a fraction of the delay, between 0 and 1" }
    }

    /**
     * The wait after the failure of attempt number [failed] (1-based), before the next one.
     *
     * Doubling with a ceiling, which is what every backend here already did; jitter is applied on top by
     * [jitteredDelayMillis] so that a caller with its own loop — as `FilenBackend` has — keeps the exact
     * behaviour it had.
     */
    fun delayMillis(failed: Int): Long {
        val base = initialDelay.inWholeMilliseconds
        if (base == 0L) return 0
        val factor = 2.0.pow((failed - 1).coerceIn(0, 30)).toLong()
        return minOf(maxDelay.inWholeMilliseconds, base * factor)
    }

    /**
     * [delayMillis] spread over `[delay * (1 - jitter), delay]`.
     *
     * Full jitter downward only: waiting *less* than the ceiling can only make a client retry sooner, never
     * later than the policy allows, and the spread is what stops a fleet from arriving together.
     */
    fun jitteredDelayMillis(failed: Int, random: Random): Long {
        val delay = delayMillis(failed)
        if (delay == 0L || jitter == 0.0) return delay
        val factor = 1.0 - jitter * random.nextDouble()
        return (delay * factor).toLong().coerceIn((delay * (1.0 - jitter)).toLong(), delay)
    }

    /** The wait [retryAfter] asks for, capped by [maxDelay] so a service cannot make a run hang for an hour. */
    fun honouringRetryAfter(retryAfter: Duration?): Long? =
        if (!respectRetryAfter || retryAfter == null) null
        else retryAfter.inWholeMilliseconds.coerceIn(0, maxDelay.inWholeMilliseconds)
}

/** What stopped a request, in the two shapes a retry decision needs. */
sealed interface Failure {

    /** The service answered, with a status and possibly a `Retry-After`. */
    data class Status(val code: Int, val retryAfter: Duration? = null) : Failure

    /** Nothing was answered: a connection, TLS or timeout failure. */
    data class Transport(val cause: Throwable? = null) : Failure

    /**
     * Answered, and repeating the request will not change the answer.
     *
     * This exists so a protocol *without* status codes can still say "do not try again": an SFTP
     * authentication failure classified as a [Status] would put an HTTP number in a place that has none, and
     * classified as a [Transport] it would be retried four times and then reported as a timeout it never was.
     */
    data class Fatal(val cause: Throwable? = null) : Failure
}

/**
 * Whether trying again can plausibly help.
 *
 * The status codes are the ones HTTP defines as transient plus the two Proton uses for backlog
 * (408 Request Timeout, 425 Too Early, 429 Too Many Requests, 500, 502, 503, 504). A 4xx that is not one
 * of those is an answer about the request, and repeating it would only waste the account's quota.
 */
fun Failure.isRetryable(): Boolean = when (this) {
    is Failure.Transport -> true
    is Failure.Status -> code in RETRYABLE_STATUS
    is Failure.Fatal -> false
}

private val RETRYABLE_STATUS = setOf(408, 425, 429, 500, 502, 503, 504)

/**
 * What a caller's own exceptions mean, so the policy never has to know what a status code is.
 *
 * The retry loop decides from a [Failure]; how a thrown exception becomes one belongs to the protocol it
 * came from. An HTTP backend uses [http] — a [RetryableHttpFailure] carries the status and any
 * `Retry-After`. A protocol with no statuses at all supplies its own: SFTP's retry hangs off
 * `JSchException` and `SftpException`, and nothing in this file has to change for that to be true.
 */
fun interface FailureClassifier {

    fun classify(failure: Throwable): Failure

    companion object {

        /**
         * The classifier for a transport that answers with status codes.
         *
         * Anything that is not a [RetryableHttpFailure] is a transport failure, which is retryable: a
         * connection that dropped says nothing about whether the request was understood.
         */
        val http: FailureClassifier = FailureClassifier { failure ->
            (failure as? RetryableHttpFailure)
                ?.let { Failure.Status(it.code, it.retryAfter) }
                ?: Failure.Transport(failure)
        }

        /** The classifier for a protocol whose failures are only ever transport failures. */
        val transportOnly: FailureClassifier = FailureClassifier { Failure.Transport(it) }
    }
}

/** One attempt about to be made after a wait, for a caller that logs what the policy decided. */
data class Attempt(
    val number: Int,
    val delayMillis: Long,
    val failure: Failure?,
    val host: String?,
)

/**
 * Caps how many requests one backend has in flight.
 *
 * A two-way sync and a backup run can otherwise fan out as far as coroutines allow, which is exactly the
 * parallelism Proton asks clients to limit. Permits are released on cancellation too, so a run that is
 * stopped does not leak them.
 */
class ConcurrencyLimiter(permits: Int) {

    init {
        require(permits >= 1) { "a limiter needs at least one permit" }
    }

    private val semaphore = Semaphore(permits)

    suspend fun <T> withPermit(block: suspend () -> T): T = semaphore.withPermit { block() }
}

/**
 * Runs [block], trying again after the wait the policy asks for while the failure is retryable.
 *
 * The last failure is rethrown unchanged when the attempts run out: the caller gets the service's own
 * answer, not a summary of it. [sleep], [random] and [onAttempt] are injected so a test can run a
 * four-attempt backoff in microseconds and assert the delays it would have waited.
 */
suspend fun <T> retrying(
    policy: RetryPolicy = RetryPolicy(),
    limiter: ConcurrencyLimiter? = null,
    sleep: suspend (Long) -> Unit = { delay(it) },
    random: Random = Random.Default,
    classify: FailureClassifier = FailureClassifier.http,
    host: String? = null,
    onAttempt: (Attempt) -> Unit = {},
    block: suspend () -> T,
): T {
    var failed: Failure? = null
    for (attempt in 1..policy.attempts) {
        if (failed != null) {
            val delay = policy.honouringRetryAfter((failed as? Failure.Status)?.retryAfter)
                ?: policy.jitteredDelayMillis(attempt - 1, random)
            onAttempt(Attempt(attempt, delay, failed, host))
            sleep(delay)
        }
        try {
            return if (limiter == null) block() else limiter.withPermit { block() }
        } catch (failure: Exception) {
            val classified = classify.classify(failure)
            if (attempt == policy.attempts || !classified.isRetryable()) throw failure
            failed = classified
        }
    }
    throw IllegalStateException("the retry loop ended without an answer, which the policy forbids")
}

/** A service answer a caller wants retried, carried as an exception so [retrying] can see it. */
class RetryableHttpFailure(
    val code: Int,
    val retryAfter: Duration? = null,
    message: String = "HTTP $code",
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * `Retry-After` in either form the HTTP specification allows: delta-seconds, or an IMF-fixdate.
 *
 * [nowMillis] is the caller's wall clock: the date form is an instant, so turning it into a wait needs to
 * know what time it is now, and a policy that read the clock itself could not be tested.
 */
fun parseRetryAfter(value: String?, nowMillis: Long): Duration? {
    val text = value?.trim()
    if (text.isNullOrEmpty()) return null
    text.toLongOrNull()?.let { seconds ->
        return if (seconds >= 0) seconds.seconds else null
    }
    val at = parseHttpDateMillis(text) ?: return null
    return (at - nowMillis).coerceAtLeast(0).milliseconds
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/**
 * An IMF-fixdate — `Sun, 06 Nov 1994 08:49:37 GMT` — as epoch milliseconds.
 *
 * Parsed by hand rather than with a date library because `core` has no calendar: `kotlinx-datetime` was
 * dropped from the dependency set, and a `Retry-After` header is one fixed format with no time zones in it
 * (the specification requires GMT).
 */
internal fun parseHttpDateMillis(text: String): Long? {
    val parts = text.split(' ', ',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    if (parts.size != 6) return null
    val day = parts[1].toIntOrNull() ?: return null
    val month = MONTHS.indexOf(parts[2]) + 1
    if (month == 0) return null
    val year = parts[3].toIntOrNull() ?: return null
    val time = parts[4].split(':')
    if (time.size != 3) return null
    val hour = time[0].toIntOrNull() ?: return null
    val minute = time[1].toIntOrNull() ?: return null
    val second = time[2].toIntOrNull() ?: return null
    if (parts[5].uppercase() != "GMT") return null
    if (day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) return null
    val days = daysFromCivil(year, month, day)
    return ((days * 86_400L) + (hour * 3_600L) + (minute * 60L) + second) * 1_000L
}

/**
 * Days since 1970-01-01 for a civil date, by Howard Hinnant's algorithm.
 *
 * Proleptic Gregorian and correct for every year a header can carry, which a naive leap-year test is not.
 */
internal fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yearOfEra = y - era * 400
    val monthIndex = if (month > 2) month - 3 else month + 9
    val dayOfYear = (153 * monthIndex + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365L + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097L + dayOfEra - 719_468L
}
