package wattsync.core.state

import kotlinx.serialization.Serializable

@Serializable
data class FileState(
    val exists: Boolean,
    val sha256: String?,
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long?,
) {
    companion object {
        val Absent = FileState(exists = false, sha256 = null, sizeBytes = 0, modifiedAtEpochMillis = null)
    }
}

@Serializable
data class SideStates(
    val source: FileState,
    val target: FileState,
)

@Serializable
data class StateFile(
    val pairs: Map<String, Map<String, SideStates>> = emptyMap(),
)

interface SyncStateStore {
    suspend fun allForPair(pairId: String): Map<String, SideStates>

    suspend fun put(pairId: String, path: String, source: FileState, target: FileState)

    suspend fun remove(pairId: String, path: String)

    /**
     * Forgets every path of [pairId], so the next run compares hashes against nothing and treats
     * the whole pair as new. Other pairs in the same file are untouched.
     */
    suspend fun clearForPair(pairId: String)
}

class InMemorySyncStateStore : SyncStateStore {
    private val pairs = mutableMapOf<String, MutableMap<String, SideStates>>()

    override suspend fun allForPair(pairId: String): Map<String, SideStates> =
        pairs[pairId]?.toMap() ?: emptyMap()

    override suspend fun put(pairId: String, path: String, source: FileState, target: FileState) {
        pairs.getOrPut(pairId) { mutableMapOf() }[path] = SideStates(source, target)
    }

    override suspend fun remove(pairId: String, path: String) {
        pairs[pairId]?.remove(path)
    }

    override suspend fun clearForPair(pairId: String) {
        pairs.remove(pairId)
    }
}
