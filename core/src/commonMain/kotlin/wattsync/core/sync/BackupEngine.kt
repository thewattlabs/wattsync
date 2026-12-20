package wattsync.core.sync

import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.hash.Hasher
import wattsync.core.log.DebugLog
import wattsync.core.log.NoOpDebugLog
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import kotlin.coroutines.cancellation.CancellationException

data class BackupRunSummary(
    val scannedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val versionedFiles: Int = 0,
    val failedFiles: Int = 0,
    val uploadedBytes: Long = 0,
) {
    fun describe(): String =
        "Backup: uploaded $uploadedFiles, skipped $skippedFiles, deleted $deletedFiles, " +
            "versioned $versionedFiles, failed $failedFiles"
}

class BackupEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val clock: Clock = Clock.System,
    private val debugLog: DebugLog = NoOpDebugLog,
) {
    suspend fun run(pair: SyncPair, source: Backend, target: Backend): BackupRunSummary {
        require(pair.mode == SyncMode.BACKUP) { "BackupEngine only supports BACKUP mode, got ${pair.mode}" }

        val startedAt = clock.now()
        val runId = startedAt.toEpochMilliseconds().toString()
        debugLog.info(TAG, "backup run $runId started for pair ${pair.id}")
        val previous = logStore.entriesForPair(pair.id)
        val baselineExists = previous.any {
            it.direction == TransferDirection.UPLOAD && it.result == TransferResult.SUCCESS
        }
        val lastUploads = previous
            .filter { it.direction == TransferDirection.UPLOAD && it.result == TransferResult.SUCCESS }
            .groupBy { it.relativePath }
            .mapValues { (_, entries) -> entries.sortedByDescending { it.timestamp }.first() }

        val sourceFiles = listOrFail(source, "source", pair, startedAt)
            .filter { !it.isDirectory && !SyncPaths.isSystemPath(it.path) }
            .sortedBy { it.path }
        val targetFiles = listOrFail(target, "target", pair, startedAt)
            .filter { !it.isDirectory && !SyncPaths.isSystemPath(it.path) }
            .associateBy { it.path }
        val sourcePaths = sourceFiles.map { it.path }.toSet()
        debugLog.debug(TAG, "scanned ${sourceFiles.size} source and ${targetFiles.size} target files")

        if (baselineExists && pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            DeletionSafety.requireNonEmptyBackupSource(sourceFiles.size, targetFiles.size, pair.allowMassDeletion)
            val vanished = targetFiles.keys.filter { it !in sourcePaths }
            DeletionSafety.requirePlausiblePlan(
                side = "target",
                deleted = vanished.size,
                surviving = targetFiles.size - vanished.size,
                allowMassDeletion = pair.allowMassDeletion,
            )
        }

        var summary = BackupRunSummary(scannedFiles = sourceFiles.size)

        for (file in sourceFiles) {
            val path = file.path
            val actionStart = clock.now()
            val bytes = try {
                source.read(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debugLog.warn(TAG, "could not read source file $path", e)
                log(pair, TransferDirection.UPLOAD, path, 0, null, TransferResult.FAILED, e.describe(), actionStart)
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
                log(pair, TransferDirection.SKIP, path, bytes.size.toLong(), hash, TransferResult.SUCCESS, null, actionStart)
                summary = summary.copy(skippedFiles = summary.skippedFiles + 1)
                continue
            }
            val tempPath = SyncPaths.tempPath(path)
            try {
                if (pair.deletionPolicy == DeletionPolicy.VERSIONED && targetEntry != null) {
                    val existing = target.read(path)
                    target.write(Paths.join(VERSIONS_DIR, runId, path), existing)
                    summary = summary.copy(versionedFiles = summary.versionedFiles + 1)
                }
                target.write(tempPath, bytes)
                target.move(tempPath, path)
                log(pair, TransferDirection.UPLOAD, path, bytes.size.toLong(), hash, TransferResult.SUCCESS, null, actionStart)
                summary = summary.copy(
                    uploadedFiles = summary.uploadedFiles + 1,
                    uploadedBytes = summary.uploadedBytes + bytes.size,
                )
            } catch (e: CancellationException) {
                cleanupTemp(target, tempPath)
                throw e
            } catch (e: Exception) {
                cleanupTemp(target, tempPath)
                debugLog.warn(TAG, "could not write target file $path", e)
                log(pair, TransferDirection.UPLOAD, path, bytes.size.toLong(), hash, TransferResult.FAILED, e.describe(), actionStart)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        if (baselineExists && pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            for ((path, entry) in targetFiles) {
                if (path in sourcePaths) continue
                val actionStart = clock.now()
                try {
                    if (pair.deletionPolicy == DeletionPolicy.VERSIONED) {
                        target.move(path, Paths.join(VERSIONS_DIR, runId, path))
                        summary = summary.copy(versionedFiles = summary.versionedFiles + 1)
                    } else {
                        target.delete(path, recursive = false)
                    }
                    log(
                        pair,
                        TransferDirection.DELETE,
                        path,
                        entry.sizeBytes ?: 0,
                        null,
                        TransferResult.SUCCESS,
                        null,
                        actionStart,
                    )
                    summary = summary.copy(deletedFiles = summary.deletedFiles + 1)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log(
                        pair,
                        TransferDirection.DELETE,
                        path,
                        entry.sizeBytes ?: 0,
                        null,
                        TransferResult.FAILED,
                        e.describe(),
                        actionStart,
                    )
                    summary = summary.copy(failedFiles = summary.failedFiles + 1)
                }
            }
        }

        return summary
    }

    private suspend fun listOrFail(
        backend: Backend,
        side: String,
        pair: SyncPair,
        startedAt: Instant,
    ): List<wattsync.core.spi.FileEntry> = try {
        backend.list("")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log(
            pair,
            TransferDirection.SKIP,
            "",
            0,
            null,
            TransferResult.FAILED,
            "$side list failed: ${e.describe()}",
            startedAt,
        )
        DeletionSafety.requireCompleteScan(side, e.describe())
        emptyList()
    }

    private suspend fun cleanupTemp(backend: Backend, tempPath: String) {
        try {
            backend.delete(tempPath, recursive = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun log(
        pair: SyncPair,
        direction: TransferDirection,
        path: String,
        sizeBytes: Long,
        plaintextSha256: String?,
        result: TransferResult,
        errorMessage: String?,
        since: Instant,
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
                durationMillis = (now - since).inWholeMilliseconds,
            ),
        )
    }

    companion object {
        const val VERSIONS_DIR = SyncPaths.VERSIONS_DIR
        private const val TAG = "BackupEngine"
    }
}
