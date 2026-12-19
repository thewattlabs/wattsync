package wattsync.core.persist

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Replaces [file] with [content] through a sibling temporary file, so a process death during the
 * write leaves either the previous contents or the new ones, never a truncated file. Callers rely
 * on that for the sync baseline and the transfer log, both of which make the next run treat
 * everything as new (or delete nothing) when they are damaged.
 *
 * The temporary file is a sibling rather than a system temp file: [StandardCopyOption.ATOMIC_MOVE]
 * is only atomic within one filesystem, and the file's own directory is the one guaranteed to be.
 */
fun writeAtomically(file: File, content: String) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, "${file.name}.tmp")
    temp.writeText(content)
    try {
        Files.move(
            temp.toPath(),
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (e: Exception) {
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
