package wattsync.core.sync

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RunAlreadyInProgressException(val pairId: String) :
    IllegalStateException("a sync run for pair $pairId is already in progress")

/**
 * Cross-component guard for one pair's run: the manual "run now" action and the scheduled
 * WorkManager worker share the same state file, transfer log and temp paths, so they must never
 * run at the same time.
 */
class PairRunLock(private val directory: File) {

    suspend fun <T> withPairLock(pairId: String, block: suspend () -> T): T {
        val handle = withContext(Dispatchers.IO) { acquire(pairId) }
            ?: throw RunAlreadyInProgressException(pairId)
        try {
            return block()
        } finally {
            withContext(Dispatchers.IO) { handle.close() }
        }
    }

    private fun acquire(pairId: String): LockHandle? {
        directory.mkdirs()
        val lockFile = File(directory, sanitize(pairId) + ".lock")
        val access = RandomAccessFile(lockFile, "rw")
        val channel: FileChannel = access.channel
        val lock: FileLock? = try {
            channel.tryLock()
        } catch (e: Exception) {
            null
        }
        if (lock == null) {
            channel.close()
            access.close()
            return null
        }
        return LockHandle(lock, channel, access)
    }

    private fun sanitize(pairId: String): String =
        pairId.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    private class LockHandle(
        private val lock: FileLock,
        private val channel: FileChannel,
        private val access: RandomAccessFile,
    ) : AutoCloseable {
        override fun close() {
            try {
                lock.release()
            } catch (e: Exception) {
            }
            try {
                channel.close()
            } catch (e: Exception) {
            }
            try {
                access.close()
            } catch (e: Exception) {
            }
        }
    }
}
