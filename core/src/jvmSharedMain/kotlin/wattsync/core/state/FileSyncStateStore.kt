package wattsync.core.state

import kotlinx.serialization.json.Json
import java.io.File
import wattsync.core.persist.writeAtomically

class FileSyncStateStore(private val file: File) : SyncStateStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cache: MutableMap<String, MutableMap<String, SideStates>>? = null

    override suspend fun allForPair(pairId: String): Map<String, SideStates> = synchronized(lock) {
        loadLocked()[pairId]?.toMap() ?: emptyMap()
    }

    override suspend fun put(pairId: String, path: String, source: FileState, target: FileState) {
        synchronized(lock) {
            loadLocked().getOrPut(pairId) { mutableMapOf() }[path] = SideStates(source, target)
            saveLocked()
        }
    }

    override suspend fun remove(pairId: String, path: String) {
        synchronized(lock) {
            loadLocked()[pairId]?.remove(path)
            saveLocked()
        }
    }

    override suspend fun clearForPair(pairId: String) {
        synchronized(lock) {
            if (loadLocked().remove(pairId) == null) return
            saveLocked()
        }
    }

    private fun loadLocked(): MutableMap<String, MutableMap<String, SideStates>> {
        if (cache == null) {
            val loaded = if (file.exists()) {
                try {
                    json.decodeFromString(StateFile.serializer(), file.readText()).pairs
                } catch (e: Exception) {
                    emptyMap()
                }
            } else {
                emptyMap()
            }
            cache = loaded.mapValues { it.value.toMutableMap() }.toMutableMap()
        }
        return cache!!
    }

    /**
     * The state file is replaced atomically: deleting it before the rename (as the previous
     * implementation did) loses the whole baseline if the process dies in between, which turns
     * the next run into a forest of conflict copies.
     */
    private fun saveLocked() {
        val snapshot = StateFile(cache!!.mapValues { it.value.toMap() })
        writeAtomically(file, json.encodeToString(StateFile.serializer(), snapshot))
    }
}
