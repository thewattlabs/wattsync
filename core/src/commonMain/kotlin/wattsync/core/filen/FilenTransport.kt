package wattsync.core.filen

/**
 * The filen hosts a backend talks to, in the order they are tried.
 *
 * filen serves one API from `filen.io` and a set of `.net` mirrors, and its own clients pick among
 * them instead of pinning one, so a mirror that stops answering does not end every run. The first
 * host is the primary; the rest are tried in order when the primary fails to answer.
 */
class FilenEndpoints(
    gateway: List<String> = DEFAULT_GATEWAY,
    ingest: List<String> = DEFAULT_INGEST,
    egest: List<String> = DEFAULT_EGEST,
) {
    val gateway: List<String> = normalize("gateway", gateway)
    val ingest: List<String> = normalize("ingest", ingest)
    val egest: List<String> = normalize("egest", egest)

    companion object {
        val DEFAULT_GATEWAY: List<String> = listOf(
            "https://gateway.filen.io",
            "https://gateway.filen.net",
            "https://gateway.filen-1.net",
            "https://gateway.filen-2.net",
            "https://gateway.filen-3.net",
        )
        val DEFAULT_INGEST: List<String> = listOf(
            "https://ingest.filen.io",
            "https://ingest.filen.net",
            "https://ingest.filen-1.net",
            "https://ingest.filen-2.net",
            "https://ingest.filen-3.net",
        )
        val DEFAULT_EGEST: List<String> = listOf(
            "https://egest.filen.io",
            "https://egest.filen.net",
            "https://egest.filen-1.net",
            "https://egest.filen-2.net",
            "https://egest.filen-3.net",
        )

        private fun normalize(name: String, hosts: List<String>): List<String> {
            require(hosts.isNotEmpty()) { "filen $name needs at least one host" }
            return hosts.map { host ->
                require(host.isNotBlank()) { "filen $name host must not be blank" }
                host.trimEnd('/')
            }
        }
    }
}

/**
 * How often a filen request is tried and how long it waits between tries.
 *
 * Every request this backend sends is safe to repeat: a chunk upload only stores the chunk at its
 * index, `upload/done` is idempotent, `dir/create` answers the uuid of a directory that already
 * has the name, and the reads have no side effect. So a failing transport or a 429/5xx answer is
 * retried rather than reported, which is what filen's own clients do.
 *
 * [attempts] counts the tries per host; a host that keeps failing moves the request to the next
 * one. [lockPolls] counts how many times a contended drive lock is asked for before the write is
 * refused, because a device that keeps the lock forever must not hang a run.
 */
class FilenRetryPolicy(
    val attempts: Int = 4,
    val initialDelayMillis: Long = 400,
    val maxDelayMillis: Long = 8_000,
    val lockPolls: Int = 20,
) {
    init {
        require(attempts >= 1) { "a filen request needs at least one attempt" }
        require(initialDelayMillis >= 0) { "filen retry delays must not be negative" }
        require(maxDelayMillis >= initialDelayMillis) {
            "the longest filen retry delay must not be shorter than the first"
        }
        require(lockPolls >= 1) { "a filen drive lock needs at least one poll" }
    }

    fun delayMillis(attempt: Int): Long {
        if (initialDelayMillis == 0L) return 0
        val shift = (attempt - 1).coerceIn(0, 20)
        return minOf(maxDelayMillis, initialDelayMillis shl shift)
    }

    companion object {
        /** One try per host and no waiting, for tests and for a caller that brings its own retries. */
        val once: FilenRetryPolicy = FilenRetryPolicy(
            attempts = 1,
            initialDelayMillis = 0,
            maxDelayMillis = 0,
            lockPolls = 1,
        )
    }
}

/**
 * Which host of a configured list to try next.
 *
 * The host that last answered stays preferred: a mirror that works is not given up in favour of a
 * primary that is only reachable after a connect timeout on every request of a run.
 */
internal class FilenHostRotation(private val hosts: List<String>) {

    private var preferred = 0

    fun ordered(): List<String> =
        if (preferred == 0) hosts else hosts.subList(preferred, hosts.size) + hosts.subList(0, preferred)

    fun prefer(host: String) {
        val index = hosts.indexOf(host)
        if (index > 0) preferred = index
    }
}
