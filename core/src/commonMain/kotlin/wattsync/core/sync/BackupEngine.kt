package wattsync.core.sync

import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.hash.Hasher
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.FileEntry
import wattsync.core.spi.hashFile
import wattsync.core.spi.moveParkingExisting
import wattsync.core.spi.recoverStagedWrites
import wattsync.core.spi.streamCopy
import kotlin.coroutines.cancellation.CancellationException

data class BackupRunSummary(
    val scannedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val versionedFiles: Int = 0,
    val restoredFiles: Int = 0,
    val failedFiles: Int = 0,
    val uploadedBytes: Long = 0,
) {
    fun describe(): String =
        "Backup: uploaded $uploadedFiles, skipped $skippedFiles, deleted $deletedFiles, " +
            "versioned $versionedFiles, restored $restoredFiles, failed $failedFiles"
}

class BackupEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val clock: Clock = Clock.System,
) {
    suspend fun run(pair: SyncPair, source: Backend, target: Backend): BackupRunSummary {
        require(pair.mode == SyncMode.BACKUP) { "BackupEngine only supports BACKUP mode, got ${pair.mode}" }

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

        val sourceListing = listOrFail(source, "source", pair, startedAt)
        val targetListing = listOrFail(target, "target", pair, startedAt)
        val sourceFiles = sourceListing.entries
            .filter { !it.isDirectory && !SyncPaths.isSystemPath(it.path) }
            .filter { !ExclusionMatcher.isExcluded(it.path, pair.exclusions) }
            .sortedBy { it.path }
        val targetFiles = targetListing.entries
            .filter { !it.isDirectory && !SyncPaths.isSystemPath(it.path) }
            .filter { !ExclusionMatcher.isExcluded(it.path, pair.exclusions) }
            .associateBy { it.path }
        val sourcePaths = sourceFiles.map { it.path }.toSet()

        var summary = BackupRunSummary(
            scannedFiles = sourceFiles.size,
            restoredFiles = sourceListing.restored.size + targetListing.restored.size,
        )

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

        for (file in sourceFiles) {
            val path = file.path
            val actionStart = clock.now()
            val last = lastUploads[path]
            val targetEntry = targetFiles[path]
            val tempPath = SyncPaths.tempPath(path)
            try {
                if (isUnchanged(source, file, last?.plaintextSha256, targetEntry)) {
                    val hash = last?.plaintextSha256
                    log(pair, TransferDirection.SKIP, path, file.sizeBytes ?: 0, hash, TransferResult.SUCCESS, null, actionStart)
                    summary = summary.copy(skippedFiles = summary.skippedFiles + 1)
                    continue
                }
                if (pair.deletionPolicy == DeletionPolicy.VERSIONED && targetEntry != null) {
                    target.duplicate(path, Paths.join(VERSIONS_DIR, runId, path), hasher, targetEntry.sizeBytes)
                    summary = summary.copy(versionedFiles = summary.versionedFiles + 1)
                }
                val result = streamCopy(source, path, target, tempPath, hasher, file.sizeBytes)
                target.moveParkingExisting(tempPath, path)
                log(
                    pair,
                    TransferDirection.UPLOAD,
                    path,
                    result.bytesCopied,
                    result.sha256Hex,
                    TransferResult.SUCCESS,
                    null,
                    actionStart,
                )
                summary = summary.copy(
                    uploadedFiles = summary.uploadedFiles + 1,
                    uploadedBytes = summary.uploadedBytes + result.bytesCopied,
                )
            } catch (e: CancellationException) {
                cleanupTemp(target, tempPath)
                throw e
            } catch (e: Exception) {
                cleanupTemp(target, tempPath)
                log(pair, TransferDirection.UPLOAD, path, file.sizeBytes ?: 0, null, TransferResult.FAILED, e.describe(), actionStart)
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

    /**
     * An unchanged file costs one read of the source and no upload: the recorded size is checked
     * first, and the content hash is only recomputed when the size still matches.
     */
    private suspend fun isUnchanged(
        source: Backend,
        file: FileEntry,
        lastSha256: String?,
        targetEntry: FileEntry?,
    ): Boolean {
        if (lastSha256.isNullOrEmpty() || targetEntry == null) return false
        val size = file.sizeBytes ?: return false
        if (targetEntry.sizeBytes != size) return false
        return hashFile(source, file.path, hasher).sha256Hex == lastSha256
    }

    private class Listing(val entries: List<FileEntry>, val restored: List<String>)

    private suspend fun listOrFail(
        backend: Backend,
        side: String,
        pair: SyncPair,
        startedAt: Instant,
    ): Listing = try {
        val entries = backend.list("")
        val recovery = backend.recoverStagedWrites(entries)
        if (recovery.restoredPaths.isEmpty()) {
            Listing(entries, emptyList())
        } else {
            for (path in recovery.restoredPaths) {
                log(
                    pair,
                    TransferDirection.SKIP,
                    path,
                    0,
                    null,
                    TransferResult.SUCCESS,
                    "restored an interrupted overwrite from the parked copy",
                    startedAt,
                )
            }
            Listing(backend.list(""), recovery.restoredPaths)
        }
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
        Listing(emptyList(), emptyList())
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
    }
}
