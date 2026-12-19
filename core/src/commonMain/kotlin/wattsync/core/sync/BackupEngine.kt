package wattsync.core.sync

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import wattsync.core.hash.Hasher
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend

data class BackupRunSummary(
    val scannedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val versionedFiles: Int = 0,
    val failedFiles: Int = 0,
    val uploadedBytes: Long = 0,
)

class BackupEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val clock: Clock = Clock.System,
) {
    suspend fun run(pair: SyncPair, source: Backend, target: Backend): BackupRunSummary {
        require(pair.mode == SyncMode.BACKUP) { "BackupEngine only supports BACKUP mode, got ${pair.mode}" }
        require(
            pair.source.encryption == SideEncryption.PLAIN &&
                pair.target.encryption == SideEncryption.PLAIN,
        ) { "Vault encryption is not supported yet" }

        val startedAt = clock.now()
        val runId = startedAt.toEpochMilliseconds().toString()
        val previous = logStore.entriesForPair(pair.id)
        val baselineExists = previous.any {
            it.direction == TransferDirection.UPLOAD && it.result == TransferResult.SUCCESS
        }
        val lastUploads = previous
            .filter { it.direction == TransferDirection.UPLOAD && it.result == TransferResult.SUCCESS }
            .groupBy { it.relativePath }
            .mapValues { (_, entries) -> entries.sortedByDescending { it.timestamp }.first() }

        val sourceFiles = source.list("")
            .filter { !it.isDirectory && !isSystemPath(it.path) }
            .sortedBy { it.path }
        val targetFiles = target.list("")
            .filter { !it.isDirectory && !isSystemPath(it.path) }
            .associateBy { it.path }
        val sourcePaths = sourceFiles.map { it.path }.toSet()

        var summary = BackupRunSummary(scannedFiles = sourceFiles.size)

        for (file in sourceFiles) {
            val path = file.path
            val bytes = try {
                source.read(path)
            } catch (e: Exception) {
                log(pair, TransferDirection.UPLOAD, path, 0, null, TransferResult.FAILED, e.message, startedAt)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
                continue
            }
            val hash = hasher.sha256Hex(bytes)
            val last = lastUploads[path]
            val targetEntry = targetFiles[path]
            if (last != null &&
                last.plaintextSha256 == hash &&
                targetEntry != null &&
                targetEntry.sizeBytes == bytes.size.toLong()
            ) {
                log(pair, TransferDirection.SKIP, path, bytes.size.toLong(), hash, TransferResult.SUCCESS, null, startedAt)
                summary = summary.copy(skippedFiles = summary.skippedFiles + 1)
                continue
            }
            val tempPath = Paths.join(TEMP_DIR, path)
            try {
                if (pair.deletionPolicy == DeletionPolicy.VERSIONED && targetEntry != null) {
                    val existing = target.read(path)
                    target.write(Paths.join(VERSIONS_DIR, runId, path), existing)
                    summary = summary.copy(versionedFiles = summary.versionedFiles + 1)
                }
                target.write(tempPath, bytes)
                target.move(tempPath, path)
                log(pair, TransferDirection.UPLOAD, path, bytes.size.toLong(), hash, TransferResult.SUCCESS, null, startedAt)
                summary = summary.copy(
                    uploadedFiles = summary.uploadedFiles + 1,
                    uploadedBytes = summary.uploadedBytes + bytes.size,
                )
            } catch (e: Exception) {
                try {
                    target.delete(tempPath, recursive = false)
                } catch (_: Exception) {
                }
                log(pair, TransferDirection.UPLOAD, path, bytes.size.toLong(), hash, TransferResult.FAILED, e.message, startedAt)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        if (baselineExists && pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            for ((path, entry) in targetFiles) {
                if (path in sourcePaths) continue
                try {
                    if (pair.deletionPolicy == DeletionPolicy.VERSIONED) {
                        target.move(path, Paths.join(VERSIONS_DIR, runId, path))
                        summary = summary.copy(versionedFiles = summary.versionedFiles + 1)
                    } else {
                        target.delete(path, recursive = false)
                    }
                    log(pair, TransferDirection.DELETE, path, entry.sizeBytes ?: 0, null, TransferResult.SUCCESS, null, startedAt)
                    summary = summary.copy(deletedFiles = summary.deletedFiles + 1)
                } catch (e: Exception) {
                    log(pair, TransferDirection.DELETE, path, entry.sizeBytes ?: 0, null, TransferResult.FAILED, e.message, startedAt)
                    summary = summary.copy(failedFiles = summary.failedFiles + 1)
                }
            }
        }

        return summary
    }

    private fun isSystemPath(path: String): Boolean =
        path == TEMP_DIR || path.startsWith("$TEMP_DIR/") ||
            path == VERSIONS_DIR || path.startsWith("$VERSIONS_DIR/")

    private suspend fun log(
        pair: SyncPair,
        direction: TransferDirection,
        path: String,
        sizeBytes: Long,
        plaintextSha256: String?,
        result: TransferResult,
        errorMessage: String?,
        startedAt: Instant,
    ) {
        val now = clock.now()
        logStore.append(
            TransferLogEntry(
                syncPairId = pair.id,
                timestamp = now,
                direction = direction,
                relativePath = path,
                sizeBytes = sizeBytes,
                plaintextSha256 = plaintextSha256,
                ciphertextSha256 = null,
                result = result,
                errorMessage = errorMessage,
                durationMillis = (now - startedAt).inWholeMilliseconds,
            ),
        )
    }

    companion object {
        const val TEMP_DIR = ".wattsync-tmp"
        const val VERSIONS_DIR = ".wattsync-versions"
    }
}
