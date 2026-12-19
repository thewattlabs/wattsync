package wattsync.core.state

import kotlinx.serialization.json.Json
import java.io.File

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

    private fun saveLocked() {
        val snapshot = StateFile(cache!!.mapValues { it.value.toMap() })
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.encodeToString(StateFile.serializer(), snapshot))
        if (file.exists() && !file.delete()) {
            throw IllegalStateException("cannot replace state file: $file")
        }
        if (!temp.renameTo(file)) {
            throw IllegalStateException("cannot move state file into place: $file")
        }
    }
}
