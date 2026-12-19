package wattsync.core.log

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class FileTransferLogStore(
    private val file: File,
    private val maxBytesBeforeCompaction: Long = DEFAULT_MAX_BYTES,
    private val retainedEntriesOnCompaction: Int = DEFAULT_RETAINED_ENTRIES,
) : TransferLogStore {

    private val lock = Any()

    override suspend fun append(entry: TransferLogEntry) {
        synchronized(lock) {
            file.parentFile?.mkdirs()
            val line = TransferLogCodec.encode(entry) + "\n"
            FileOutputStream(file, true).use { out ->
                out.write(line.encodeToByteArray())
                out.flush()
                out.fd.sync()
            }
            if (file.length() > maxBytesBeforeCompaction) {
                compact()
            }
        }
    }

    override suspend fun entriesForPair(pairId: String): List<TransferLogEntry> =
        allEntries().filter { it.syncPairId == pairId }

    /**
     * A single damaged line must never make the whole log unreadable: the log drives backup
     * baselines, so unreadable entries are skipped instead of failing the run.
     */
    override suspend fun allEntries(): List<TransferLogEntry> {
        if (!file.exists()) return emptyList()
        synchronized(lock) {
            val entries = mutableListOf<TransferLogEntry>()
            file.forEachLine { line ->
                if (line.isNotBlank()) {
                    try {
                        entries.add(TransferLogCodec.decode(line))
                    } catch (e: Exception) {
                        // Skip a truncated or otherwise unreadable record.
                    }
                }
            }
            return entries
        }
    }

    private fun compact() {
        val survivors = mutableListOf<String>()
        file.forEachLine { line ->
            if (line.isNotBlank()) {
                survivors.add(line)
                while (survivors.size > retainedEntriesOnCompaction) survivors.removeAt(0)
            }
        }
        val rewritten = survivors.joinToString("") { "$it\n" }
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(rewritten)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: Exception) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 8L * 1024 * 1024
        const val DEFAULT_RETAINED_ENTRIES = 20_000
    }
}
