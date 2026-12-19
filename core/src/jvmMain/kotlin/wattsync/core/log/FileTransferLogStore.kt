package wattsync.core.log

import java.io.File

class FileTransferLogStore(private val file: File) : TransferLogStore {

    override suspend fun append(entry: TransferLogEntry) {
        synchronized(this) {
            file.parentFile?.mkdirs()
            file.appendText(TransferLogCodec.encode(entry) + "\n")
        }
    }

    override suspend fun entriesForPair(pairId: String): List<TransferLogEntry> =
        allEntries().filter { it.syncPairId == pairId }

    override suspend fun allEntries(): List<TransferLogEntry> {
        if (!file.exists()) return emptyList()
        return file.readLines()
            .filter { it.isNotBlank() }
            .map { TransferLogCodec.decode(it) }
    }
}
