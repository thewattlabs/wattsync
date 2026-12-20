package wattsync.core.log

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class DebugLogEntrySurrogate(
    val timestamp: String,
    val level: String,
    val tag: String,
    val message: String,
    val throwable: String? = null,
)

/**
 * One JSON line per entry, rotated at [maxBytesBeforeRotation]. Rotation rather than an
 * unbounded file: the log is opt-in, so it must not be able to fill the device either.
 *
 * A damaged line is skipped when reading, like the transfer log: a crash mid-write must not make
 * the rest of the diagnostics unreadable, which is when they matter.
 */
class FileDebugLog(
    private val file: File,
    private val clock: Clock = Clock.System,
    private val maxBytesBeforeRotation: Long = DEFAULT_MAX_BYTES,
    private val maxRotatedFiles: Int = DEFAULT_MAX_ROTATED_FILES,
) : DebugLog {

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun log(level: DebugLevel, tag: String, message: String, throwable: Throwable?) {
        val line = encode(redactedEntry(clock, level, tag, message, throwable)) + "\n"
        synchronized(lock) {
            file.parentFile?.mkdirs()
            rotateIfNeeded()
            FileOutputStream(file, true).use { out ->
                out.write(line.encodeToByteArray())
                out.flush()
                out.fd.sync()
            }
        }
    }

    override suspend fun entries(minLevel: DebugLevel, limit: Int): List<DebugLogEntry> {
        if (!file.exists()) return emptyList()
        synchronized(lock) {
            val result = mutableListOf<DebugLogEntry>()
            file.forEachLine { line ->
                if (line.isNotBlank()) {
                    try {
                        val decoded = decode(line)
                        if (decoded.level >= minLevel) result.add(decoded)
                    } catch (e: Exception) {
                        // Skip a truncated or unreadable record rather than losing the whole log.
                    }
                }
            }
            return result.takeLast(limit)
        }
    }

    override suspend fun clear() {
        synchronized(lock) {
            file.delete()
            (1..maxRotatedFiles).forEach { index -> rotated(index).delete() }
        }
    }

    private fun rotateIfNeeded() {
        if (!file.exists() || file.length() < maxBytesBeforeRotation) return
        rotated(maxRotatedFiles).delete()
        for (index in maxRotatedFiles downTo 2) {
            val from = rotated(index - 1)
            if (from.exists()) {
                Files.move(from.toPath(), rotated(index).toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        Files.move(file.toPath(), rotated(1).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun rotated(index: Int) = File(file.parentFile, "${file.name}.$index")

    private fun encode(value: DebugLogEntry): String = json.encodeToString(
        DebugLogEntrySurrogate.serializer(),
        DebugLogEntrySurrogate(
            timestamp = value.timestamp.toString(),
            level = value.level.name,
            tag = value.tag,
            message = value.message,
            throwable = value.throwable,
        ),
    )

    private fun decode(line: String): DebugLogEntry {
        val surrogate = json.decodeFromString(DebugLogEntrySurrogate.serializer(), line)
        return DebugLogEntry(
            timestamp = kotlin.time.Instant.parse(surrogate.timestamp),
            level = DebugLevel.valueOf(surrogate.level),
            tag = surrogate.tag,
            message = surrogate.message,
            throwable = surrogate.throwable,
        )
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 4L * 1024 * 1024
        const val DEFAULT_MAX_ROTATED_FILES = 3
    }
}
