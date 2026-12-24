package wattsync.core.webdav

import kotlin.time.Instant

data class DavEntry(
    val href: String,
    val isCollection: Boolean,
    val etag: String?,
    val contentLength: Long?,
    val lastModified: String?,
) {
    val modifiedAtEpochMillis: Long? get() = parseHttpDate(lastModified)
}

/**
 * One member of a `sync-collection` report.
 *
 * A member is either a resource the server is describing ([entry], with the properties the request asked for) or one it
 * is reporting as gone ([entry] is `null` and [notFound] is `true`). The two are distinguished by the response's own
 * status rather than by missing properties, because a server is allowed to omit `getetag` — and "no etag" and "not
 * there" must never be the same answer.
 */
data class DavSyncMember(val href: String, val entry: DavEntry?, val notFound: Boolean)

/**
 * A parsed `sync-collection` report (RFC 6578).
 *
 * [token] is the token to send next; [truncated] is the report's own answer that it holds only part of what changed,
 * which is what stops a page from being read as a statement about the whole tree.
 */
data class DavSyncReport(val token: String?, val members: List<DavSyncMember>, val truncated: Boolean)

expect object DavParser {
    fun parseMultistatus(xml: String): List<DavEntry>

    fun parseSyncReport(xml: String): DavSyncReport
}

private val MONTHS = mapOf(
    "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
    "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
)

internal fun parseHttpDate(value: String?): Long? {
    if (value.isNullOrBlank()) return null
    val trimmed = value.trim()
    isoToMillis(trimmed)?.let { return it }
    return rfc1123ToMillis(trimmed)
}

private fun isoToMillis(value: String): Long? = try {
    Instant.parse(value).toEpochMilliseconds()
} catch (e: Exception) {
    null
}

private fun rfc1123ToMillis(value: String): Long? {
    val tokens = value.split(' ', ',', '\t').filter { it.isNotEmpty() }
    if (tokens.size < 5) return null
    val dayIndex = tokens.indexOfFirst { it.length <= 2 && it.all(Char::isDigit) }
    if (dayIndex < 0 || dayIndex + 3 >= tokens.size) return null
    val day = tokens[dayIndex].toIntOrNull() ?: return null
    val month = MONTHS[tokens[dayIndex + 1].take(3).lowercase()] ?: return null
    val year = tokens[dayIndex + 2].toIntOrNull() ?: return null
    val time = tokens[dayIndex + 3].split(':')
    if (time.size != 3) return null
    val hour = time[0].toIntOrNull() ?: return null
    val minute = time[1].toIntOrNull() ?: return null
    val second = time[2].toIntOrNull() ?: return null
    val iso = buildString {
        append(year.toString().padStart(4, '0'))
        append('-')
        append(month.toString().padStart(2, '0'))
        append('-')
        append(day.toString().padStart(2, '0'))
        append('T')
        append(hour.toString().padStart(2, '0'))
        append(':')
        append(minute.toString().padStart(2, '0'))
        append(':')
        append(second.toString().padStart(2, '0'))
        append('Z')
    }
    return isoToMillis(iso)
}
