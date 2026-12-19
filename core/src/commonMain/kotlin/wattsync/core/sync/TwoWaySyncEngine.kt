package wattsync.core.sync

import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.hash.Hasher
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.hashFile
import wattsync.core.spi.moveParkingExisting
import wattsync.core.spi.recoverStagedWrites
import wattsync.core.spi.streamCopy
import kotlin.coroutines.cancellation.CancellationException
import wattsync.core.state.FileState
import wattsync.core.state.SyncStateStore

data class TwoWayRunSummary(
    val scannedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val downloadedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val conflictFiles: Int = 0,
    val unchangedFiles: Int = 0,
    val restoredFiles: Int = 0,
    val failedFiles: Int = 0,
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0,
) {
    fun describe(): String =
        "Two-way: up $uploadedFiles, down $downloadedFiles, deleted $deletedFiles, " +
            "conflicts $conflictFiles, restored $restoredFiles, failed $failedFiles"
}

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

private enum class DecisionKind {
    UNCHANGED,
    COPY_TO_TARGET,
    COPY_TO_SOURCE,
    DELETE_ON_TARGET,
    DELETE_ON_SOURCE,
    KEEP_TARGET,
    KEEP_BOTH,
    MANUAL,
    DROP_BASELINE,
}

private data class Decision(
    val kind: DecisionKind,
    val sNow: FileState? = null,
    val tNow: FileState? = null,
    val repairBaseline: Boolean = false,
    val conflict: Boolean = false,
    val note: String? = null,
    val reason: String? = null,
)

class TwoWaySyncEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val stateStore: SyncStateStore,
    private val clock: Clock = Clock.System,
) {

    suspend fun run(pair: SyncPair, source: Backend, target: Backend): TwoWayRunSummary {
        require(pair.mode == SyncMode.TWO_WAY) { "TwoWaySyncEngine only supports TWO_WAY mode, got ${pair.mode}" }

        val startedAt = clock.now()
        val run = Run(pair, source, target, startedAt.toEpochMilliseconds().toString(), startedAt)
        val previous = stateStore.allForPair(pair.id)

        val sourceScan = run.scan(source, previous.mapValues { it.value.source }, "source")
        val targetScan = run.scan(target, previous.mapValues { it.value.target }, "target")

        val unknown = sourceScan.unknown + targetScan.unknown
        val sourceNow = sourceScan.files
        val targetNow = targetScan.files

        val allPaths = (sourceNow.keys + targetNow.keys + previous.keys + unknown)
            .distinct()
            .filter { !SyncPaths.isSystemPath(it) }
            .filter { pair.exclusions.isEmpty() || !ExclusionMatcher.isExcluded(it, pair.exclusions) }
            .sorted()

        val decisions = mutableMapOf<String, Decision>()
        for (path in allPaths) {
            if (path in unknown) continue
            decisions[path] = decide(path, previous[path], sourceNow[path], targetNow[path], pair)
        }

        val deleteOnTarget = decisions.values.count { it.kind == DecisionKind.DELETE_ON_TARGET }
        val deleteOnSource = decisions.values.count { it.kind == DecisionKind.DELETE_ON_SOURCE }
        DeletionSafety.requirePlausiblePlan(
            side = "target",
            deleted = deleteOnTarget,
            surviving = targetNow.size - deleteOnTarget,
            allowMassDeletion = pair.allowMassDeletion,
        )
        DeletionSafety.requirePlausiblePlan(
            side = "source",
            deleted = deleteOnSource,
            surviving = sourceNow.size - deleteOnSource,
            allowMassDeletion = pair.allowMassDeletion,
        )

        run.summary = run.summary.copy(
            scannedFiles = allPaths.size,
            failedFiles = sourceScan.failed + targetScan.failed,
        )

        for (path in allPaths) {
            val decision = decisions[path] ?: continue
            run.apply(path, decision)
        }
        return run.summary
    }

    private fun decide(
        path: String,
        prev: wattsync.core.state.SideStates?,
        sNow: FileState?,
        tNow: FileState?,
        pair: SyncPair,
    ): Decision {
        val sChange = detectChange(prev?.source, sNow)
        val tChange = detectChange(prev?.target, tNow)
        return when {
            sChange == Change.UNCHANGED && tChange == Change.UNCHANGED -> Decision(
                DecisionKind.UNCHANGED,
                sNow = sNow,
                tNow = tNow,
                repairBaseline = prev == null && sNow != null && tNow != null,
            )
            sChange == Change.DELETED && tChange == Change.DELETED -> Decision(DecisionKind.DROP_BASELINE)
            sChange != Change.UNCHANGED && tChange == Change.UNCHANGED -> sourceSideDecision(path, sNow, tNow, pair)
            sChange == Change.UNCHANGED && tChange != Change.UNCHANGED -> targetSideDecision(path, sNow, tNow, pair)
            else -> conflictDecision(path, sNow, tNow, pair)
        }
    }

    private fun sourceSideDecision(path: String, sNow: FileState?, tNow: FileState?, pair: SyncPair): Decision {
        if (sNow == null) {
            if (tNow == null) return Decision(DecisionKind.DROP_BASELINE)
            return if (pair.deletionPolicy == DeletionPolicy.KEEP_ON_TARGET) {
                Decision(DecisionKind.KEEP_TARGET, sNow = FileState.Absent, tNow = tNow)
            } else {
                Decision(DecisionKind.DELETE_ON_TARGET, tNow = tNow)
            }
        }
        return Decision(DecisionKind.COPY_TO_TARGET, sNow = sNow, tNow = tNow)
    }

    private fun targetSideDecision(path: String, sNow: FileState?, tNow: FileState?, pair: SyncPair): Decision {
        if (tNow == null) {
            if (sNow == null) return Decision(DecisionKind.DROP_BASELINE)
            return if (pair.deletionPolicy == DeletionPolicy.KEEP_ON_TARGET) {
                Decision(DecisionKind.KEEP_TARGET, sNow = sNow, tNow = FileState.Absent)
            } else {
                Decision(DecisionKind.DELETE_ON_SOURCE, sNow = sNow)
            }
        }
        return Decision(DecisionKind.COPY_TO_SOURCE, sNow = sNow, tNow = tNow)
    }

    private fun conflictDecision(path: String, sNow: FileState?, tNow: FileState?, pair: SyncPair): Decision {
        if (sNow != null && tNow != null && sNow.sha256 == tNow.sha256) {
            return Decision(DecisionKind.UNCHANGED, sNow = sNow, tNow = tNow, repairBaseline = true)
        }
        val deleteAllowed = pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET
        return when (pair.conflictPolicy) {
            ConflictPolicy.SOURCE_WINS -> when {
                sNow == null && !deleteAllowed -> Decision(
                    DecisionKind.MANUAL,
                    conflict = true,
                    reason = "source wins, but deletes are blocked by the keep-on-target policy",
                )
                sNow == null -> Decision(
                    DecisionKind.DELETE_ON_TARGET,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: source wins",
                )
                else -> Decision(
                    DecisionKind.COPY_TO_TARGET,
                    sNow = sNow,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: source wins",
                )
            }
            ConflictPolicy.TARGET_WINS -> when {
                tNow == null && !deleteAllowed -> Decision(
                    DecisionKind.MANUAL,
                    conflict = true,
                    reason = "target wins, but deletes are blocked by the keep-on-target policy",
                )
                tNow == null -> Decision(
                    DecisionKind.DELETE_ON_SOURCE,
                    sNow = sNow,
                    conflict = true,
                    note = "resolved: target wins",
                )
                else -> Decision(
                    DecisionKind.COPY_TO_SOURCE,
                    sNow = sNow,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: target wins",
                )
            }
            ConflictPolicy.NEWEST_WINS -> when (newestWinner(sNow, tNow)) {
                Side.SOURCE -> Decision(
                    DecisionKind.COPY_TO_TARGET,
                    sNow = sNow,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: newest wins (source)",
                )
                Side.TARGET -> Decision(
                    DecisionKind.COPY_TO_SOURCE,
                    sNow = sNow,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: newest wins (target)",
                )
                null -> Decision(
                    DecisionKind.MANUAL,
                    conflict = true,
                    reason = "newest-wins cannot decide (missing or equal modification times)",
                )
            }
            ConflictPolicy.KEEP_BOTH -> when {
                sNow != null && tNow != null ->
                    Decision(DecisionKind.KEEP_BOTH, sNow = sNow, tNow = tNow, conflict = true)
                sNow != null -> Decision(
                    DecisionKind.COPY_TO_TARGET,
                    sNow = sNow,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: kept both, delete-vs-edit decided for the existing file",
                )
                tNow != null -> Decision(
                    DecisionKind.COPY_TO_SOURCE,
                    sNow = sNow,
                    tNow = tNow,
                    conflict = true,
                    note = "resolved: kept both, delete-vs-edit decided for the existing file",
                )
                else -> Decision(DecisionKind.DROP_BASELINE)
            }
            ConflictPolicy.MANUAL -> Decision(
                DecisionKind.MANUAL,
                conflict = true,
                reason = "manual conflict resolution required",
            )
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

    private data class ScanResult(
        val files: Map<String, FileState>,
        val unknown: Set<String>,
        val failed: Int,
    )

    private inner class Run(
        val pair: SyncPair,
        val source: Backend,
        val target: Backend,
        val runId: String,
        val startedAt: Instant,
    ) {
        var summary = TwoWayRunSummary()

        suspend fun scan(backend: Backend, baseline: Map<String, FileState>, side: String): ScanResult {
            val files = mutableMapOf<String, FileState>()
            val unknown = mutableSetOf<String>()
            var failed = 0
            val entries = try {
                val listed = backend.list("")
                val recovery = backend.recoverStagedWrites(listed)
                if (recovery.restoredPaths.isEmpty()) {
                    listed
                } else {
                    for (path in recovery.restoredPaths) {
                        log(
                            TransferDirection.SKIP,
                            path,
                            0,
                            null,
                            TransferResult.SUCCESS,
                            "restored an interrupted overwrite from the parked copy",
                            startedAt,
                        )
                    }
                    summary = summary.copy(restoredFiles = summary.restoredFiles + recovery.restoredPaths.size)
                    backend.list("")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(
                    TransferDirection.SKIP,
                    "",
                    0,
                    null,
                    TransferResult.FAILED,
                    "list failed: ${e.describe()}",
                    startedAt,
                )
                DeletionSafety.requireCompleteScan(side, e.describe())
                return ScanResult(emptyMap(), emptySet(), 1)
            }
            for (entry in entries) {
                if (entry.isDirectory || SyncPaths.isSystemPath(entry.path)) continue
                if (pair.exclusions.isNotEmpty() && ExclusionMatcher.isExcluded(entry.path, pair.exclusions)) continue
                val base = baseline[entry.path]
                val reusable = base != null && base.exists && base.sha256 != null &&
                    base.sizeBytes == (entry.sizeBytes ?: -1L) &&
                    base.modifiedAtEpochMillis != null &&
                    base.modifiedAtEpochMillis == entry.modifiedAtEpochMillis
                val hash = if (reusable) {
                    base!!.sha256!!
                } else {
                    try {
                        hashFile(backend, entry.path, hasher).sha256Hex
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log(
                            TransferDirection.SKIP,
                            entry.path,
                            entry.sizeBytes ?: 0,
                            null,
                            TransferResult.FAILED,
                            "scan read failed: ${e.describe()}",
                            startedAt,
                        )
                        unknown.add(entry.path)
                        failed++
                        continue
                    }
                }
                files[entry.path] = FileState(true, hash, entry.sizeBytes ?: 0, entry.modifiedAtEpochMillis)
            }
            return ScanResult(files, unknown, failed)
        }

        suspend fun apply(path: String, decision: Decision) {
            if (decision.conflict && decision.note != null) logConflict(path, decision.note)
            when (decision.kind) {
                DecisionKind.UNCHANGED -> {
                    if (decision.repairBaseline && decision.sNow != null && decision.tNow != null) {
                        stateStore.put(pair.id, path, decision.sNow, decision.tNow)
                    }
                    summary = summary.copy(unchangedFiles = summary.unchangedFiles + 1)
                }
                DecisionKind.DROP_BASELINE -> stateStore.remove(pair.id, path)
                DecisionKind.COPY_TO_TARGET -> applySourceSide(path, decision.sNow, decision.tNow)
                DecisionKind.COPY_TO_SOURCE -> applyTargetSide(path, decision.sNow, decision.tNow)
                DecisionKind.DELETE_ON_TARGET -> propagateDelete(path, decision.tNow, target, Side.TARGET)
                DecisionKind.DELETE_ON_SOURCE -> propagateDelete(path, decision.sNow, source, Side.SOURCE)
                DecisionKind.KEEP_TARGET -> {
                    if (pair.deletionPolicy == DeletionPolicy.KEEP_ON_TARGET) {
                        stateStore.put(
                            pair.id,
                            path,
                            decision.sNow ?: FileState.Absent,
                            decision.tNow ?: FileState.Absent,
                        )
                        summary = summary.copy(unchangedFiles = summary.unchangedFiles + 1)
                    }
                }
                DecisionKind.KEEP_BOTH -> keepBoth(path, decision)
                DecisionKind.MANUAL -> manualSkip(path, decision.reason ?: "manual conflict resolution required")
            }
            if (decision.conflict) summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
        }

        private suspend fun keepBoth(path: String, decision: Decision) {
            val sNow = decision.sNow
            val tNow = decision.tNow
            if (sNow == null || tNow == null) {
                manualSkip(path, "keep-both needs a file on both sides")
                return
            }
            try {
                val conflictPath = Paths.conflictPath(path, runId)
                val conflictTempPath = SyncPaths.tempPath(conflictPath)
                val result = target.duplicate(path, conflictTempPath, hasher, tNow.sizeBytes)
                target.moveParkingExisting(conflictTempPath, conflictPath)
                stateStore.put(
                    pair.id,
                    conflictPath,
                    FileState.Absent,
                    FileState(true, result.sha256Hex, result.bytesCopied, tNow.modifiedAtEpochMillis),
                )
                logConflict(path, "resolved: kept both, target version saved as $conflictPath")
                applySourceSide(path, sNow, tNow)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(
                    TransferDirection.CONFLICT,
                    path,
                    tNow.sizeBytes,
                    null,
                    TransferResult.FAILED,
                    e.describe(),
                    startedAt,
                )
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        suspend fun applySourceSide(path: String, sNow: FileState?, tNow: FileState?) {
            if (sNow == null) {
                propagateDelete(path, tNow, target, Side.TARGET)
                return
            }
            val actionStart = clock.now()
            val tempPath = SyncPaths.tempPath(path)
            try {
                val result = streamCopy(source, path, target, tempPath, hasher, sNow.sizeBytes)
                val hash = result.sha256Hex
                target.moveParkingExisting(tempPath, path)
                stateStore.put(
                    pair.id,
                    path,
                    FileState(true, hash, result.bytesCopied, sNow.modifiedAtEpochMillis),
                    FileState(true, hash, result.bytesCopied, null),
                )
                log(TransferDirection.UPLOAD, path, result.bytesCopied, hash, TransferResult.SUCCESS, null, actionStart)
                summary = summary.copy(
                    uploadedFiles = summary.uploadedFiles + 1,
                    uploadedBytes = summary.uploadedBytes + result.bytesCopied,
                )
            } catch (e: CancellationException) {
                cleanupTemp(path, target)
                throw e
            } catch (e: Exception) {
                cleanupTemp(path, target)
                log(
                    TransferDirection.UPLOAD,
                    path,
                    sNow.sizeBytes,
                    sNow.sha256,
                    TransferResult.FAILED,
                    e.describe(),
                    actionStart,
                )
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        suspend fun applyTargetSide(path: String, sNow: FileState?, tNow: FileState?) {
            if (tNow == null) {
                propagateDelete(path, sNow, source, Side.SOURCE)
                return
            }
            val actionStart = clock.now()
            val tempPath = SyncPaths.tempPath(path)
            try {
                val result = streamCopy(target, path, source, tempPath, hasher, tNow.sizeBytes)
                val hash = result.sha256Hex
                source.moveParkingExisting(tempPath, path)
                stateStore.put(
                    pair.id,
                    path,
                    FileState(true, hash, result.bytesCopied, null),
                    FileState(true, hash, result.bytesCopied, tNow.modifiedAtEpochMillis),
                )
                log(TransferDirection.DOWNLOAD, path, result.bytesCopied, hash, TransferResult.SUCCESS, null, actionStart)
                summary = summary.copy(
                    downloadedFiles = summary.downloadedFiles + 1,
                    downloadedBytes = summary.downloadedBytes + result.bytesCopied,
                )
            } catch (e: CancellationException) {
                cleanupTemp(path, source)
                throw e
            } catch (e: Exception) {
                cleanupTemp(path, source)
                log(
                    TransferDirection.DOWNLOAD,
                    path,
                    tNow.sizeBytes,
                    tNow.sha256,
                    TransferResult.FAILED,
                    e.describe(),
                    actionStart,
                )
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        private suspend fun propagateDelete(
            path: String,
            existingOnOtherSide: FileState?,
            otherSide: Backend,
            deletedOn: Side,
        ) {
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
            val actionStart = clock.now()
            try {
                if (pair.deletionPolicy == DeletionPolicy.VERSIONED) {
                    otherSide.move(path, Paths.join(SyncPaths.VERSIONS_DIR, runId, path))
                } else {
                    otherSide.delete(path, recursive = false)
                }
                log(
                    TransferDirection.DELETE,
                    path,
                    existingOnOtherSide.sizeBytes,
                    null,
                    TransferResult.SUCCESS,
                    null,
                    actionStart,
                )
                stateStore.remove(pair.id, path)
                summary = summary.copy(deletedFiles = summary.deletedFiles + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(
                    TransferDirection.DELETE,
                    path,
                    existingOnOtherSide.sizeBytes,
                    null,
                    TransferResult.FAILED,
                    e.describe(),
                    actionStart,
                )
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
            }
        }

        private suspend fun manualSkip(path: String, reason: String) {
            log(TransferDirection.CONFLICT, path, 0, null, TransferResult.PARTIAL, reason, startedAt)
        }

        private suspend fun logConflict(path: String, resolution: String) {
            log(TransferDirection.CONFLICT, path, 0, null, TransferResult.SUCCESS, resolution, startedAt)
        }

        private suspend fun cleanupTemp(path: String, backend: Backend) {
            try {
                backend.delete(SyncPaths.tempPath(path), recursive = false)
            } catch (e: CancellationException) {
                throw e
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
    }
}

internal fun Throwable.describe(): String {
    val message = message
    return if (message.isNullOrBlank()) this::class.simpleName ?: "unknown error" else "$message"
}
