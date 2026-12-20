package wattsync.core.log

import kotlin.time.Clock
import kotlin.time.Instant

enum class DebugLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

data class DebugLogEntry(
    val timestamp: Instant,
    val level: DebugLevel,
    val tag: String,
    val message: String,
    val throwable: String? = null,
)

/**
 * A diagnostic log for the person using the app.
 *
 * Two rules decide what may be written here, and neither is enforced by redaction:
 *
 * - a call site never passes a passphrase, password, token, key or file *content*. Log the shape of
 *   what happened (counts, decisions, paths, error classes), never the secret that made it happen;
 * - the log is opt-in. It records file paths and host names, so it is only written when the user
 *   turns it on, and it stays on the device unless the user exports it.
 *
 * [redactSecrets] is a last-resort net for the shapes a secret usually takes if one slips through.
 * A regex cannot know that a bare 32-character string is a key, so a call site cannot rely on it.
 */
interface DebugLog {
    suspend fun log(level: DebugLevel, tag: String, message: String, throwable: Throwable? = null)

    suspend fun entries(minLevel: DebugLevel = DebugLevel.DEBUG, limit: Int = 500): List<DebugLogEntry>

    suspend fun clear()

    suspend fun debug(tag: String, message: String) = log(DebugLevel.DEBUG, tag, message)

    suspend fun info(tag: String, message: String) = log(DebugLevel.INFO, tag, message)

    suspend fun warn(tag: String, message: String, throwable: Throwable? = null) =
        log(DebugLevel.WARN, tag, message, throwable)

    suspend fun error(tag: String, message: String, throwable: Throwable? = null) =
        log(DebugLevel.ERROR, tag, message, throwable)
}

class InMemoryDebugLog(private val clock: Clock = Clock.System) : DebugLog {
    private val entries = mutableListOf<DebugLogEntry>()

    override suspend fun log(level: DebugLevel, tag: String, message: String, throwable: Throwable?) {
        entries.add(redactedEntry(clock, level, tag, message, throwable))
    }

    override suspend fun entries(minLevel: DebugLevel, limit: Int): List<DebugLogEntry> =
        entries.filter { it.level >= minLevel }.takeLast(limit)

    override suspend fun clear() {
        entries.clear()
    }
}

object NoOpDebugLog : DebugLog {
    override suspend fun log(level: DebugLevel, tag: String, message: String, throwable: Throwable?) = Unit

    override suspend fun entries(minLevel: DebugLevel, limit: Int): List<DebugLogEntry> = emptyList()

    override suspend fun clear() = Unit
}

internal fun redactedEntry(
    clock: Clock,
    level: DebugLevel,
    tag: String,
    message: String,
    throwable: Throwable?,
) = DebugLogEntry(
    timestamp = clock.now(),
    level = level,
    tag = tag,
    message = message.redactSecrets(),
    throwable = throwable?.let { "${it::class.simpleName}: ${it.message}".redactSecrets() },
)

private val SECRET_PATTERNS = listOf(
    Regex(
        """(?i)\b(password|passwd|passphrase|secret|token|api[_-]?key|private[_-]?key|credentials?)\b(\s*[:=]\s*)\S+""",
    ) to "$1$2[REDACTED]",
    Regex("""(?i)\b(authorization\s*:\s*)(bearer|basic)\s+\S+""") to "$1$2 [REDACTED]",
    Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9+/=._~-]{8,}""") to "$1 [REDACTED]",
)

/**
 * Best-effort removal of the shapes a secret takes when it is logged by accident: `password=…`,
 * `Authorization: Bearer …`, `token: …`. A value the caller passes on its own, with no label and no
 * `Bearer` in front of it, is invisible to this function — the call site must not pass it at all.
 */
fun String.redactSecrets(): String =
    SECRET_PATTERNS.fold(this) { text, (pattern, replacement) -> pattern.replace(text, replacement) }
