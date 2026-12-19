package wattsync.core.spi

import wattsync.core.paths.Paths

data class StagedWriteRecovery(
    val restoredPaths: List<String>,
)

/**
 * Restores files that an interrupted overwrite left behind under a parked name.
 *
 * An overwrite parks the previous version as `<name>.wattsync-parked` before renaming the new
 * version into place. If the process dies in between, the parked copy is the only remaining copy
 * and every scan hides it, so the file would look deleted and a two-way run would propagate that
 * deletion to the other side. Restoring it before the scan keeps the deletion decision honest.
 *
 * A parked copy is only restored when the live name is absent: when it is present the live copy is
 * the newer version and the parked one is a leftover that the next overwrite reclaims.
 */
suspend fun Backend.recoverStagedWrites(entries: List<FileEntry>): StagedWriteRecovery {
    val present = entries.mapTo(mutableSetOf()) { it.path }
    val restored = mutableListOf<String>()
    for (entry in entries) {
        val name = Paths.name(entry.path)
        if (!name.endsWith(PARKED_SUFFIX)) continue
        val originalName = name.removeSuffix(PARKED_SUFFIX)
        if (originalName.isEmpty()) continue
        val parent = Paths.parent(entry.path)
        val original = if (parent.isEmpty()) originalName else "$parent/$originalName"
        if (original in present) continue
        move(entry.path, original)
        present.remove(entry.path)
        present.add(original)
        restored.add(original)
    }
    return StagedWriteRecovery(restored)
}
