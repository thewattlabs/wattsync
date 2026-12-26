package wattsync.core.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import wattsync.core.persist.writeAtomically

/**
 * The digest manifest in a file that outlives the process.
 *
 * One file for every pair, replaced atomically, cached behind a lock — the shape `FileChangeCursorStore` and
 * `FileSyncStateStore` already use, because the three have the same failure to avoid: a half-written file read as
 * a shorter one. Corrupt content reads as *empty* rather than throwing, and an empty manifest makes the next run
 * record what it writes, which is the harmless direction; the alternative would fail a run because a bookkeeping
 * file the user never sees was damaged.
 *
 * What is *not* harmless is inventing a match, so a record that cannot be decoded is dropped whole: a partially
 * decoded record could compare a digest against the wrong path.
 */
@Serializable
data class DigestManifestFile(
    val pairs: Map<String, Map<String, Map<String, DigestRecord>>> = emptyMap(),
    val cursors: Map<String, Map<String, VerifyCursor>> = emptyMap(),
)

class FileDigestManifestStore(private val file: File) : DigestManifestStore {

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cache: DigestManifestFile? = null

    override suspend fun allForPair(pairId: String): Map<PairSide, Map<String, DigestRecord>> =
        synchronized(lock) {
            val sides = loadLocked().pairs[pairId] ?: return@synchronized emptyMap()
            PairSide.entries.mapNotNull { side ->
                sides[side.name]?.let { side to it }
            }.toMap()
        }

    override suspend fun record(pairId: String, side: PairSide, path: String, record: DigestRecord) {
        synchronized(lock) {
            val current = loadLocked()
            val pairs = current.pairs.toMutableMap()
            val sides = (pairs[pairId] ?: emptyMap()).toMutableMap()
            val paths = (sides[side.name] ?: emptyMap()).toMutableMap()
            paths[path] = record
            sides[side.name] = paths.toMap()
            pairs[pairId] = sides.toMap()
            saveLocked(current.copy(pairs = pairs.toMap()))
        }
    }

    override suspend fun forget(pairId: String, side: PairSide, path: String) {
        synchronized(lock) {
            val current = loadLocked()
            val paths = current.pairs[pairId]?.get(side.name)?.toMutableMap() ?: return@synchronized
            if (paths.remove(path) == null) return@synchronized
            val sides = current.pairs[pairId]!!.toMutableMap()
            sides[side.name] = paths.toMap()
            val pairs = current.pairs.toMutableMap()
            pairs[pairId] = sides.toMap()
            saveLocked(current.copy(pairs = pairs.toMap()))
        }
    }

    override suspend fun clearForPair(pairId: String) {
        synchronized(lock) {
            val current = loadLocked()
            val pairs = current.pairs.toMutableMap()
            val cursors = current.cursors.toMutableMap()
            val hadRecords = pairs.remove(pairId) != null
            val hadCursor = cursors.remove(pairId) != null
            if (!hadRecords && !hadCursor) return@synchronized
            saveLocked(DigestManifestFile(pairs.toMap(), cursors.toMap()))
        }
    }

    override suspend fun cursor(pairId: String, side: PairSide): VerifyCursor? = synchronized(lock) {
        loadLocked().cursors[pairId]?.get(side.name)
    }

    override suspend fun putCursor(pairId: String, side: PairSide, cursor: VerifyCursor) {
        synchronized(lock) {
            val current = loadLocked()
            val cursors = current.cursors.toMutableMap()
            val sides = (cursors[pairId] ?: emptyMap()).toMutableMap()
            sides[side.name] = cursor
            cursors[pairId] = sides.toMap()
            saveLocked(current.copy(cursors = cursors.toMap()))
        }
    }

    override suspend fun clearCursor(pairId: String, side: PairSide) {
        synchronized(lock) {
            val current = loadLocked()
            val sides = current.cursors[pairId]?.toMutableMap() ?: return@synchronized
            if (sides.remove(side.name) == null) return@synchronized
            val cursors = current.cursors.toMutableMap()
            if (sides.isEmpty()) cursors.remove(pairId) else cursors[pairId] = sides.toMap()
            saveLocked(current.copy(cursors = cursors.toMap()))
        }
    }

    private fun loadLocked(): DigestManifestFile {
        if (cache == null) {
            cache = if (file.exists()) {
                try {
                    json.decodeFromString(DigestManifestFile.serializer(), file.readText())
                } catch (e: Exception) {
                    DigestManifestFile()
                }
            } else {
                DigestManifestFile()
            }
        }
        return cache!!
    }

    private fun saveLocked(snapshot: DigestManifestFile) {
        cache = snapshot
        writeAtomically(file, json.encodeToString(DigestManifestFile.serializer(), snapshot))
    }
}
