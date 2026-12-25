package wattsync.core.vault

import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.metadataOrNull

/**
 * Finds the parts of a vault nothing can reach.
 *
 * A directory in the vault is a storage directory of one object per child, so creating one is a
 * write of `dir.c9r` and a write of the `d/` directory its id points at. Two clients racing that, or
 * one client killed between the two, can leave a `d/` directory that no `dir.c9r` names any more.
 * Nothing will ever read it again, and nothing will ever delete it: it is invisible ciphertext that
 * goes on being counted against the user's storage.
 *
 * Reported, never removed. A directory can be unreachable for a moment while another client is
 * still writing it, and guessing wrong here costs the user their data.
 */
object VaultDiagnostics {

    suspend fun unreachableDataDirectories(backend: Backend, vault: Vault): List<String> {
        val entries = try {
            backend.list(Vault.DATA_DIR)
        } catch (e: NotFoundException) {
            return emptyList()
        }
        val dataDirectories = entries
            .asSequence()
            .filter { it.isDirectory }
            .filter { it.path.count { char -> char == '/' } == 2 }
            .map { it.path }
            .toSet()
        if (dataDirectories.isEmpty()) return emptyList()

        val directoryNodes = entries
            .asSequence()
            .filter { it.isDirectory }
            .groupBy { Paths.parent(it.path) }

        val reachable = mutableSetOf<String>()
        val pending = ArrayDeque<String>()
        pending.addLast(vault.dirPath(""))
        while (pending.isNotEmpty()) {
            val contentPath = pending.removeFirst()
            if (!reachable.add(contentPath)) continue
            for (node in directoryNodes[contentPath].orEmpty()) {
                val dirFile = Paths.join(node.path, Vault.DIR_FILE_NAME)
                val dirFileMeta = backend.metadataOrNull(dirFile) ?: continue
                if (dirFileMeta.isDirectory) continue
                val dirId = try {
                    backend.read(dirFile).decodeToString()
                } catch (e: NotFoundException) {
                    continue
                }
                pending.addLast(vault.dirPath(dirId))
            }
        }
        return dataDirectories.filter { it !in reachable }.sorted()
    }
}
