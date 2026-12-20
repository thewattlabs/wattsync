package wattsync.core.log

import kotlinx.serialization.Serializable

@Serializable
data class RunRecordFile(
    val runs: List<RunRecord> = emptyList(),
)

interface RunRecordStore {
    suspend fun append(record: RunRecord)

    suspend fun recentRuns(limit: Int = 50): List<RunRecord>

    suspend fun runsForPair(pairId: String, limit: Int = 50): List<RunRecord>

    suspend fun clearForPair(pairId: String)
}

class InMemoryRunRecordStore : RunRecordStore {
    private val records = mutableListOf<RunRecord>()

    override suspend fun append(record: RunRecord) {
        records.add(record)
    }

    override suspend fun recentRuns(limit: Int): List<RunRecord> =
        records.sortedByDescending { it.startedAt }.take(limit)

    override suspend fun runsForPair(pairId: String, limit: Int): List<RunRecord> =
        records.filter { it.syncPairId == pairId }.sortedByDescending { it.startedAt }.take(limit)

    override suspend fun clearForPair(pairId: String) {
        records.removeAll { it.syncPairId == pairId }
    }
}
