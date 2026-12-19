package wattsync.core.sync

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import wattsync.core.hash.Hasher
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.state.FileState
import wattsync.core.state.SyncStateStore

data class TwoWayRunSummary(
    val scannedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val downloadedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val conflictFiles: Int = 0,
    val unchangedFiles: Int = 0,
    val failedFiles: Int = 0,
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0,
)

private enum class Change {
    UNCHANGED,
    CREATED,
    MODIFIED,
    DELETED,
}

private enum class Side {
    SOURCE,
    TARGET,
}

class TwoWaySyncEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val stateStore: SyncStateStore,
    private val clock: Clock = Clock.System,
) {
    suspend fun run(pair: SyncPair, source: Backend, target: Backend): TwoWayRunSummary {
        require(pair.mode == SyncMode.TWO_WAY) { "TwoWaySyncEngine only supports TWO_WAY mode, got ${pair.mode}" }
        require(
            pair.source.encryption == SideEncryption.PLAIN &&
                pair.target.encryption == SideEncryption.PLAIN,
        ) { "Vault encryption is not supported yet" }

        val startedAt = clock.now()
        val run = Run(pair, source, target, startedAt.toEpochMilliseconds().toString(), startedAt)
        val previous = stateStore.allForPair(pair.id)
        val sourceScan = run.scan(source, previous.mapValues { it.value.source })
        val targetScan = run.scan(target, previous.mapValues { it.value.target })
        val sourceNow = sourceScan.files
        val targetNow = targetScan.files

        val allPaths = (sourceNow.keys + targetNow.keys + previous.keys)
            .distinct()
            .filter { !SyncPaths.isSystemPath(it) }
            .sorted()

        run.summary = run.summary.copy(
            scannedFiles = allPaths.size,
            failedFiles = sourceScan.failed + targetScan.failed,
        )

        for (path in allPaths) {
            val prev = previous[path]
            val sNow = sourceNow[path]
            val tNow = targetNow[path]
            val sChange = detectChange(prev?.source, sNow)
            val tChange = detectChange(prev?.target, tNow)
            when {
                sChange == Change.UNCHANGED && tChange == Change.UNCHANGED -> {
                    if (prev == null && sNow != null && tNow != null) {
                        stateStore.put(pair.id, path, sNow, tNow)
                    }
                    run.summary = run.summary.copy(unchangedFiles = run.summary.unchangedFiles + 1)
                }
                sChange == Change.DELETED && tChange == Change.DELETED -> {
                    stateStore.remove(pair.id, path)
                }
                sChange != Change.UNCHANGED && tChange == Change.UNCHANGED -> {
                    run.applySourceSide(path, sNow, tNow)
                }
                sChange == Change.UNCHANGED && tChange != Change.UNCHANGED -> {
                    run.applyTargetSide(path, sNow, tNow)
                }
                else -> {
                    run.resolveConflict(path, sNow, tNow)
                }
            }
        }
        return run.summary
    }

    private fun detectChange(before: FileState?, now: FileState?): Change {
        val existedBefore = before?.exists == true
        val existsNow = now != null
        return when {
            !existedBefore && !existsNow -> Change.UNCHANGED
            existedBefore && existsNow ->
                if (before!!.sha256 != null && before.sha256 == now!!.sha256) {
                    Change.UNCHANGED
                } else {
                    Change.MODIFIED
                }
            existedBefore -> Change.DELETED
            else -> Change.CREATED
        }
    }

    private data class ScanResult(val files: Map<String, FileState>, val failed: Int)

    private inner class Run(
        val pair: SyncPair,
        val source: Backend,
        val target: Backend,
        val runId: String,
        val startedAt: Instant,
    ) {
        var summary = TwoWayRunSummary()

        suspend fun scan(backend: Backend, baseline: Map<String, FileState>): ScanResult {
            val files = mutableMapOf<String, FileState>()
            var failed = 0
            val entries = try {
                backend.list("")
            } catch (e: Exception) {
                log(TransferDirection.SKIP, "", 0, null, TransferResult.FAILED, "list failed: ${e.message}")
                return ScanResult(emptyMap(), 1)
            }
            for (entry in entries) {
                if (entry.isDirectory || SyncPaths.isSystemPath(entry.path)) continue
                val base = baseline[entry.path]
                val reusable = base != null && base.exists && base.sha256 != null &&
                    base.sizeBytes == (entry.sizeBytes ?: -1L) &&
                    base.modifiedAtEpochMillis != null &&
                    base.modifiedAtEpochMillis == entry.modifiedAtEpochMillis
                val hash = if (reusable) {
                    base!!.sha256!!
                } else {
                    try {
                        hasher.sha256Hex(backend.read(entry.path))
                    } catch (e: Exception) {
                        log(
                            TransferDirection.SKIP,
                            entry.path,
                            entry.sizeBytes ?: 0,
                            null,
                            TransferResult.FAILED,
                            "scan read failed: ${e.message}",
                        )
                        failed++
                        continue
                    }
                }
                files[entry.path] = FileState(true, hash, entry.sizeBytes ?: 0, entry.modifiedAtEpochMillis)
            }
            return ScanResult(files, failed)
        }

        suspend fun applySourceSide(path: String, sNow: FileState?, tNow: FileState?) {
            if (sNow == null) {
                propagateDelete(path, tNow, target, Side.TARGET)
                return
            }
            try {
                val bytes = source.read(path)
                val hash = hasher.sha256Hex(bytes)
                val tempPath = Paths.join(SyncPaths.TEMP_DIR, path)
                target.write(tempPath, bytes)
                target.move(tempPath, path)
                stateStore.put(
                    pair.id,
                    path,
                    FileState(true, hash, bytes.size.toLong(), sNow.modifiedAtEpochMillis),
                    FileState(true, hash, bytes.size.toLong(), null),
                )
                log(TransferDirection.UPLOAD, path, bytes.size.toLong(), hash, TransferResult.SUCCESS, null)
                summary = summary.copy(
                    uploadedFiles = summary.uploadedFiles + 1,
                    uploadedBytes = summary.uploadedBytes + bytes.size,
                )
            } catch (e: Exception) {
                cleanupTemp(path, target)
                log(TransferDirection.UPLOAD, path, sNow.sizeBytes, sNow.sha256, TransferResult.FAILED, e.message)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        suspend fun applyTargetSide(path: String, sNow: FileState?, tNow: FileState?) {
            if (tNow == null) {
                propagateDelete(path, sNow, source, Side.SOURCE)
                return
            }
            try {
                val bytes = target.read(path)
                val hash = hasher.sha256Hex(bytes)
                val tempPath = Paths.join(SyncPaths.TEMP_DIR, path)
                source.write(tempPath, bytes)
                source.move(tempPath, path)
                stateStore.put(
                    pair.id,
                    path,
                    FileState(true, hash, bytes.size.toLong(), null),
                    FileState(true, hash, bytes.size.toLong(), tNow.modifiedAtEpochMillis),
                )
                log(TransferDirection.DOWNLOAD, path, bytes.size.toLong(), hash, TransferResult.SUCCESS, null)
                summary = summary.copy(
                    downloadedFiles = summary.downloadedFiles + 1,
                    downloadedBytes = summary.downloadedBytes + bytes.size,
                )
            } catch (e: Exception) {
                cleanupTemp(path, source)
                log(TransferDirection.DOWNLOAD, path, tNow.sizeBytes, tNow.sha256, TransferResult.FAILED, e.message)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        private suspend fun propagateDelete(path: String, existingOnOtherSide: FileState?, otherSide: Backend, deletedOn: Side) {
            if (existingOnOtherSide == null) {
                stateStore.remove(pair.id, path)
                return
            }
            if (pair.deletionPolicy == DeletionPolicy.KEEP_ON_TARGET) {
                val absent = FileState.Absent
                if (deletedOn == Side.SOURCE) {
                    stateStore.put(pair.id, path, absent, existingOnOtherSide)
                } else {
                    stateStore.put(pair.id, path, existingOnOtherSide, absent)
                }
                return
            }
            try {
                if (pair.deletionPolicy == DeletionPolicy.VERSIONED) {
                    otherSide.move(path, Paths.join(SyncPaths.VERSIONS_DIR, runId, path))
                } else {
                    otherSide.delete(path, recursive = false)
                }
                log(TransferDirection.DELETE, path, existingOnOtherSide.sizeBytes, null, TransferResult.SUCCESS, null)
                stateStore.remove(pair.id, path)
                summary = summary.copy(deletedFiles = summary.deletedFiles + 1)
            } catch (e: Exception) {
                log(TransferDirection.DELETE, path, existingOnOtherSide.sizeBytes, null, TransferResult.FAILED, e.message)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        suspend fun resolveConflict(path: String, sNow: FileState?, tNow: FileState?) {
            if (sNow != null && tNow != null && sNow.sha256 == tNow.sha256) {
                stateStore.put(pair.id, path, sNow, tNow)
                summary = summary.copy(unchangedFiles = summary.unchangedFiles + 1)
                return
            }
            when (pair.conflictPolicy) {
                ConflictPolicy.SOURCE_WINS -> {
                    if (sNow == null && !deleteAllowed()) {
                        manualSkip(path, "source wins, but deletes are blocked by the keep-on-target policy")
                    } else {
                        logConflict(path, "resolved: source wins")
                        applySourceSide(path, sNow, tNow)
                        summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
                    }
                }
                ConflictPolicy.TARGET_WINS -> {
                    if (tNow == null && !deleteAllowed()) {
                        manualSkip(path, "target wins, but deletes are blocked by the keep-on-target policy")
                    } else {
                        logConflict(path, "resolved: target wins")
                        applyTargetSide(path, sNow, tNow)
                        summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
                    }
                }
                ConflictPolicy.NEWEST_WINS -> {
                    when (newestWinner(sNow, tNow)) {
                        Side.SOURCE -> {
                            logConflict(path, "resolved: newest wins (source)")
                            applySourceSide(path, sNow, tNow)
                            summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
                        }
                        Side.TARGET -> {
                            logConflict(path, "resolved: newest wins (target)")
                            applyTargetSide(path, sNow, tNow)
                            summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
                        }
                        null -> manualSkip(path, "newest-wins cannot decide (missing or equal modification times)")
                    }
                }
                ConflictPolicy.KEEP_BOTH -> {
                    if (sNow != null && tNow != null) {
                        try {
                            val targetBytes = target.read(path)
                            val conflictPath = Paths.conflictPath(path, runId)
                            target.write(conflictPath, targetBytes)
                            val conflictHash = hasher.sha256Hex(targetBytes)
                            stateStore.put(
                                pair.id,
                                conflictPath,
                                FileState.Absent,
                                FileState(true, conflictHash, targetBytes.size.toLong(), tNow.modifiedAtEpochMillis),
                            )
                            logConflict(path, "resolved: kept both, target version saved as $conflictPath")
                            applySourceSide(path, sNow, tNow)
                            summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
                        } catch (e: Exception) {
                            log(TransferDirection.CONFLICT, path, tNow.sizeBytes, null, TransferResult.FAILED, e.message)
                            summary = summary.copy(failedFiles = summary.failedFiles + 1)
                        }
                    } else {
                        logConflict(path, "resolved: kept both, delete-vs-edit decided for the existing file")
                        if (sNow != null) {
                            applySourceSide(path, sNow, tNow)
                        } else {
                            applyTargetSide(path, sNow, tNow)
                        }
                        summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
                    }
                }
                ConflictPolicy.MANUAL -> manualSkip(path, "manual conflict resolution required")
            }
        }

        private fun newestWinner(sNow: FileState?, tNow: FileState?): Side? = when {
            sNow == null && tNow == null -> null
            sNow == null -> Side.TARGET
            tNow == null -> Side.SOURCE
            else -> {
                val sMtime = sNow.modifiedAtEpochMillis
                val tMtime = tNow.modifiedAtEpochMillis
                when {
                    sMtime == null || tMtime == null -> null
                    sMtime > tMtime -> Side.SOURCE
                    tMtime > sMtime -> Side.TARGET
                    else -> null
                }
            }
        }

        private fun deleteAllowed(): Boolean = pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET

        private suspend fun manualSkip(path: String, reason: String) {
            log(TransferDirection.CONFLICT, path, 0, null, TransferResult.PARTIAL, reason)
            summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
        }

        private suspend fun logConflict(path: String, resolution: String) {
            log(TransferDirection.CONFLICT, path, 0, null, TransferResult.SUCCESS, resolution)
        }

        private suspend fun cleanupTemp(path: String, backend: Backend) {
            try {
                backend.delete(Paths.join(SyncPaths.TEMP_DIR, path), recursive = false)
            } catch (_: Exception) {
            }
        }

        suspend fun log(
            direction: TransferDirection,
            path: String,
            sizeBytes: Long,
            plaintextSha256: String?,
            result: TransferResult,
            errorMessage: String?,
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
    }
}
