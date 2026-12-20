package wattsync.core.log

import java.io.File
import kotlinx.serialization.json.Json
import wattsync.core.persist.writeAtomically

class FileRunRecordStore(
    private val file: File,
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
) : RunRecordStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cache: MutableList<RunRecord>? = null

    override suspend fun append(record: RunRecord) {
        synchronized(lock) {
            val records = loadLocked()
            records.add(record)
            while (records.size > maxRecords) {
                records.removeAt(0)
            }
            saveLocked()
        }
    }

    override suspend fun recentRuns(limit: Int): List<RunRecord> = synchronized(lock) {
        loadLocked().sortedByDescending { it.startedAt }.take(limit)
    }

    override suspend fun runsForPair(pairId: String, limit: Int): List<RunRecord> = synchronized(lock) {
        loadLocked().filter { it.syncPairId == pairId }.sortedByDescending { it.startedAt }.take(limit)
    }

    override suspend fun clearForPair(pairId: String) {
        synchronized(lock) {
            if (!loadLocked().removeAll { it.syncPairId == pairId }) return
            saveLocked()
        }
    }

    private fun loadLocked(): MutableList<RunRecord> {
        if (cache == null) {
            cache = if (file.exists()) {
                try {
                    json.decodeFromString(RunRecordFile.serializer(), file.readText())
                        .runs.toMutableList()
                } catch (e: Exception) {
                    mutableListOf()
                }
            } else {
                mutableListOf()
            }
        }
        return cache!!
    }

    private fun saveLocked() {
        writeAtomically(file, json.encodeToString(RunRecordFile.serializer(), RunRecordFile(cache!!.toList())))
    }

    companion object {
        const val DEFAULT_MAX_RECORDS = 500
    }
}
