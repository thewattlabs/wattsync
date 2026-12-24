package wattsync.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToLong
import kotlin.time.Instant

private val byteUnits = listOf("KiB", "MiB", "GiB", "TiB")

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < byteUnits.lastIndex) {
        value /= 1024.0
        unit++
    }
    val tenths = (value * 10.0).roundToLong()
    return "${tenths / 10}.${tenths % 10} ${byteUnits[unit]}"
}

/**
 * A moment in the device's own locale and time zone.
 *
 * The app used to print `Instant.toString()`, which is ISO-8601 in UTC: correct, unambiguous and unreadable for the
 * person deciding whether the last run was this morning or yesterday evening.
 */
fun formatTimestamp(instant: Instant): String {
    val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
        .withZone(ZoneId.systemDefault())
    return formatter.format(java.time.Instant.ofEpochMilli(instant.toEpochMilliseconds()))
}

fun formatDuration(millis: Long): String {
    if (millis < 0) return ""
    val totalSeconds = millis / 1000
    if (totalSeconds < 1) return "${millis} ms"
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        hours > 0 -> "$hours h $minutes min"
        minutes > 0 -> "$minutes min $seconds s"
        else -> "$seconds s"
    }
}

/**
 * A long path with its middle removed rather than its end.
 *
 * The last segments are what identify a file: a path elided at the end shows a folder the reader already knows and hides
 * the name they are looking for.
 */
fun middleEllipsize(value: String, limit: Int = LOG_PATH_CHARS): String {
    if (value.length <= limit) return value
    val head = (limit - 1) / 2
    val tail = limit - 1 - head
    return value.take(head) + "…" + value.takeLast(tail)
}

/** How much of a path a one-line log row shows before its middle is dropped. */
const val LOG_PATH_CHARS = 44

/**
 * What a picked folder is called to the person who picked it.
 *
 * The stored location of a local folder is a `content://` tree URI, which is what the storage layer needs and not
 * something to show: the card used to read `LOCAL content://com.android.externalstorage.documents/tree/primary%3ADCIM`.
 */
fun folderDisplayName(context: Context, location: String): String {
    if (location.isBlank()) return location
    val uri = runCatching { Uri.parse(location) }.getOrNull() ?: return location
    val name = runCatching { DocumentFile.fromTreeUri(context, uri)?.name }.getOrNull()
    return name?.takeIf { it.isNotBlank() } ?: location
}
