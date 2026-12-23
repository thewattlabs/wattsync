package wattsync.core.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import wattsync.core.persist.writeAtomically

/**
 * Where each pair stands in each side's change log, in a file that outlives the process.
 *
 * A cursor is what turns a run into "ask what changed": without one the next run has to walk the tree again, which is the
 * traversal Proton's rules forbid and the cost every other backend pays by scanning. Keeping it in memory only would mean
 * every restart scans — the run that most needs the saving is the first one after the app was closed — so it is written
 * here, one file for every pair, and replaced atomically: a half-written cursor file read as an empty one is a scan, but a
 * corrupt one is worse.
 *
 * Cursors are keyed by pair and side, which is the granularity the engines ask for. A side is one backend, and a Proton
 * backend is bound to one volume, so a pair that spans two volumes gets two cursors under two sides — the same key shape
 * covers both without the store having to know what a volume is.
 */
@Serializable
data class ChangeCursorFile(
    val cursors: Map<String, Map<String, String>> = emptyMap(),
)

class FileChangeCursorStore(private val file: File) : ChangeCursorStore {

    private val json = Json { ignoreUnknownKeys = true }

    private val lock = Any()

    private var cache: MutableMap<String, MutableMap<String, String>>? = null

    override suspend fun cursor(pairId: String, side: PairSide): String? = synchronized(lock) {
        loadLocked()[pairId]?.get(side.name)
    }

    override suspend fun put(pairId: String, side: PairSide, cursor: String) {
        synchronized(lock) {
            loadLocked().getOrPut(pairId) { mutableMapOf() }[side.name] = cursor
            saveLocked()
        }
    }

    override suspend fun forget(pairId: String, side: PairSide) {
        synchronized(lock) {
            val sides = loadLocked()[pairId] ?: return
            if (sides.remove(side.name) == null) return
            if (sides.isEmpty()) loadLocked().remove(pairId)
            saveLocked()
        }
    }

    override suspend fun forgetPair(pairId: String) {
        synchronized(lock) {
            if (loadLocked().remove(pairId) == null) return
            saveLocked()
        }
    }

    private fun loadLocked(): MutableMap<String, MutableMap<String, String>> {
        if (cache == null) {
            val loaded = if (file.exists()) {
                try {
                    json.decodeFromString(ChangeCursorFile.serializer(), file.readText()).cursors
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
        val snapshot = ChangeCursorFile(cache!!.mapValues { it.value.toMap() })
        writeAtomically(file, json.encodeToString(ChangeCursorFile.serializer(), snapshot))
    }
}
