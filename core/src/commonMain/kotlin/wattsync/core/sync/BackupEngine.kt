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
import wattsync.core.spi.Change
import wattsync.core.spi.ChangePage
import wattsync.core.spi.FileEntry
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.metadataOrNull
import wattsync.core.state.ChangeCursorStore
import wattsync.core.state.DigestManifestStore
import wattsync.core.state.DigestRecord
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.state.PairSide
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

/**
 * One-way copy of a source into a target.
 *
 * A run asks the source's change feed first. With a cursor stored from the previous run, the feed answers
 * what changed instead of the run walking the whole tree — which is what Proton asks clients for, and what a
 * large account needs anyway. Everything else is unchanged: the same per-file hash comparison decides whether
 * a file is copied, the same guards decide whether a deletion may happen, and a run that cannot use the feed
 * — no feed, no cursor, a refused cursor, a page that does not cover the whole tree — scans exactly as it did
 * before and stores the cursor for next time.
 *
 * A run that could not apply a change forgets the cursor rather than advancing it. Advancing would put that
 * change behind the next cursor, where the feed never offers it again and only a full scan would find it; the
 * run that follows a failure scans instead, which is certain at the cost of one listing.
 */
class BackupEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val clock: Clock = Clock.System,
    private val debugLog: DebugLog = NoOpDebugLog,
    private val cursors: ChangeCursorStore = InMemoryChangeCursorStore(),
    private val manifests: DigestManifestStore = InMemoryDigestManifestStore(),
    private val observer: RunObserver = RunObserver.None,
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

        val sourceRecords = manifests.allForPair(pair.id)[PairSide.SOURCE].orEmpty()

        val page = changesSinceLastRun(pair, source)
        if (page != null) {
            debugLog.info(
                TAG,
                "pair ${pair.id}: applying ${page.changes.size} changes instead of scanning the source",
            )
            return runFromChanges(pair, source, target, page, lastUploads, sourceRecords, baselineExists, runId, startedAt)
        }

        return runFromScan(pair, source, target, lastUploads, sourceRecords, baselineExists, runId, startedAt)
    }

    private suspend fun runFromScan(
        pair: SyncPair,
        source: Backend,
        target: Backend,
        lastUploads: Map<String, TransferLogEntry>,
        sourceRecords: Map<String, DigestRecord>,
        baselineExists: Boolean,
        runId: String,
        startedAt: Instant,
    ): BackupRunSummary {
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
            summary = syncFile(
                pair = pair,
                source = source,
                target = target,
                path = file.path,
                sourceSize = file.sizeBytes,
                sourceModifiedAt = file.modifiedAtEpochMillis,
                lastUpload = lastUploads[file.path],
                sourceRecord = sourceRecords[file.path],
                targetEntry = targetFiles[file.path],
                runId = runId,
                summary = summary,
            )
        }

        if (baselineExists && pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            for ((path, entry) in targetFiles) {
                if (path in sourcePaths) continue
                summary = deleteOnTarget(pair, target, path, entry.sizeBytes ?: 0, runId, summary)
            }
        }

        rememberCursor(pair, source)
        return summary
    }

    /**
     * The changes since the last run, or `null` when this run has to scan.
     *
     * A stored cursor is what makes a run incremental; without one there is nothing to ask the feed for. A
     * cursor the service refuses is forgotten rather than retried, because a cursor is only meaningful to the
     * service that issued it. And a page that does not cover the whole subtree is refused outright — even when
     * it happens to carry no deletions — because the next page's absence of a path would otherwise be read as
     * that path having been deleted.
     */
    private suspend fun changesSinceLastRun(pair: SyncPair, source: Backend): ChangePage? {
        val feed = source.changeFeed ?: return null
        val cursor = cursors.cursor(pair.id, PairSide.SOURCE) ?: return null
        val page = try {
            feed.changes(cursor)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TAG, "pair ${pair.id}: the source change feed refused the stored cursor", e)
            cursors.forget(pair.id, PairSide.SOURCE)
            return null
        }
        return try {
            DeletionSafety.requireCompleteChangeCoverage("source", page)
            page
        } catch (e: DeletionSafetyException) {
            debugLog.warn(TAG, "pair ${pair.id}: falling back to a scan", e)
            null
        }
    }

    private suspend fun runFromChanges(
        pair: SyncPair,
        source: Backend,
        target: Backend,
        page: ChangePage,
        lastUploads: Map<String, TransferLogEntry>,
        sourceRecords: Map<String, DigestRecord>,
        baselineExists: Boolean,
        runId: String,
        startedAt: Instant,
    ): BackupRunSummary {
        val changed = mutableListOf<String>()
        val gone = mutableListOf<String>()
        for (change in page.changes) {
            when (change) {
                is Change.Created -> changed += change.path
                is Change.Updated -> changed += change.path
                is Change.Deleted -> gone += change.path
                is Change.Moved -> {
                    gone += change.from
                    changed += change.path
                }
            }
        }

        var summary = BackupRunSummary(scannedFiles = page.changes.size)

        for (path in changed.distinct()) {
            if (SyncPaths.isSystemPath(path)) continue
            val metadata = try {
                source.metadata(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotFoundException) {
                debugLog.debug(TAG, "pair ${pair.id}: $path is gone already, nothing to copy")
                continue
            } catch (e: Exception) {
                log(pair, TransferDirection.UPLOAD, path, 0, null, TransferResult.FAILED, e.describe(), startedAt)
                summary = summary.copy(failedFiles = summary.failedFiles + 1)
                continue
            }
            if (metadata.isDirectory) continue
            val targetEntry = target.metadataOrNull(path)?.let { entry ->
                FileEntry(path, entry.isDirectory, entry.sizeBytes, entry.modifiedAtEpochMillis, entry.etag)
            }
            summary = syncFile(
                pair = pair,
                source = source,
                target = target,
                path = path,
                sourceSize = metadata.sizeBytes,
                sourceModifiedAt = metadata.modifiedAtEpochMillis,
                lastUpload = lastUploads[path],
                sourceRecord = sourceRecords[path],
                targetEntry = targetEntry,
                runId = runId,
                summary = summary,
            )
        }

        val deletions = gone.distinct().filterNot { SyncPaths.isSystemPath(it) }
        if (deletions.isNotEmpty() && baselineExists && pair.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            DeletionSafety.requirePlausiblePlan(
                side = "target",
                deleted = deletions.size,
                surviving = (lastUploads.keys - deletions.toSet()).size,
                allowMassDeletion = pair.allowMassDeletion,
            )
            for (path in deletions) {
                summary = deleteOnTarget(pair, target, path, 0, runId, summary)
            }
        }

        if (summary.failedFiles == 0) {
            cursors.put(pair.id, PairSide.SOURCE, page.cursor)
        } else {
            cursors.forget(pair.id, PairSide.SOURCE)
        }
        return summary
    }

    /**
     * Copies one file, or decides it is already there.
     *
     * [targetEntry] is what the target listing said, when this run has one. An incremental run does not list
     * the target, so it passes `null`: the file changed, and copying it again is the point.
     */
    private suspend fun syncFile(
        pair: SyncPair,
        source: Backend,
        target: Backend,
        path: String,
        sourceSize: Long?,
        sourceModifiedAt: Long?,
        lastUpload: TransferLogEntry?,
        sourceRecord: DigestRecord?,
        targetEntry: FileEntry?,
        runId: String,
        summary: BackupRunSummary,
    ): BackupRunSummary {
        val actionStart = clock.now()
        observer.onFileStarted(path, sourceSize)
        // The cheap answer, before anything is read: a source whose own size and modification time still match what the
        // last successful upload recorded has not been written since, so the digest on record is the one a read would
        // produce. It is the incremental trade `rsync` makes by default — a rewrite that preserves both numbers is not
        // noticed — and an integrity check at any depth is the answer for whoever needs the bytes compared (#245).
        val untouched = sourceRecord != null &&
            sourceModifiedAt != null &&
            sourceRecord.modifiedAtEpochMillis == sourceModifiedAt &&
            sourceRecord.sizeBytes == sourceSize &&
            lastUpload?.plaintextSha256 == sourceRecord.sha256 &&
            targetEntry?.sizeBytes == sourceRecord.sizeBytes
        if (untouched) {
            remember(
                pair = pair,
                path = path,
                digest = DigestRecords.digestOf(sourceRecord),
                sourceModifiedAtEpochMillis = sourceModifiedAt,
                targetModifiedAtEpochMillis = targetEntry?.modifiedAtEpochMillis,
            )
            log(
                pair,
                TransferDirection.SKIP,
                path,
                sourceRecord.sizeBytes,
                sourceRecord.sha256,
                TransferResult.SUCCESS,
                null,
                actionStart,
                reason = "unchanged since the last upload",
            )
            return summary.copy(skippedFiles = summary.skippedFiles + 1)
        }
        // First pass: the digest, without holding the file. It is what the skip decision is made of, and on an untouched
        // tree it is the only read a run pays for a file — the same one a whole-file run paid, minus the buffer.
        val incoming = try {
            digestOf(source, path, hasher, target.contentWitness?.kind) { read ->
                observer.onBytes(path, read, sourceSize)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TAG, "could not read source file $path", e)
            log(pair, TransferDirection.UPLOAD, path, 0, null, TransferResult.FAILED, e.describe(), actionStart)
            return summary.copy(failedFiles = summary.failedFiles + 1)
        }
        val hash = incoming.sha256
        if (lastUpload != null &&
            lastUpload.plaintextSha256 == hash &&
            targetEntry != null &&
            targetEntry.sizeBytes == incoming.sizeBytes
        ) {
            remember(
                pair = pair,
                path = path,
                digest = incoming,
                sourceModifiedAtEpochMillis = sourceModifiedAt,
                targetModifiedAtEpochMillis = targetEntry?.modifiedAtEpochMillis,
            )
            log(
                pair,
                TransferDirection.SKIP,
                path,
                incoming.sizeBytes,
                hash,
                TransferResult.SUCCESS,
                null,
                actionStart,
                reason = "the digest matched the last upload",
            )
            return summary.copy(skippedFiles = summary.skippedFiles + 1)
        }
        val tempPath = SyncPaths.tempPath(path)
        return try {
            var next = summary
            if (pair.deletionPolicy == DeletionPolicy.VERSIONED && targetEntry != null) {
                keepVersion(pair, target, path, runId)
                next = next.copy(versionedFiles = next.versionedFiles + 1)
            }
            // Second pass: the copy itself, streamed when both ends can carry it.
            val copied = copyInto(source, target, path, tempPath, hasher, target.contentWitness?.kind) { read ->
                observer.onBytes(path, read, sourceSize)
            }
            target.move(tempPath, path)
            remember(
                pair = pair,
                path = path,
                digest = copied,
                sourceModifiedAtEpochMillis = sourceModifiedAt,
                targetModifiedAtEpochMillis = targetEntry?.modifiedAtEpochMillis,
            )
            log(pair, TransferDirection.UPLOAD, path, copied.sizeBytes, copied.sha256, TransferResult.SUCCESS, null, actionStart)
            next.copy(
                uploadedFiles = next.uploadedFiles + 1,
                uploadedBytes = next.uploadedBytes + copied.sizeBytes,
            )
        } catch (e: CancellationException) {
            cleanupTemp(target, tempPath)
            throw e
        } catch (e: Exception) {
            cleanupTemp(target, tempPath)
            debugLog.warn(TAG, "could not write target file $path", e)
            log(pair, TransferDirection.UPLOAD, path, incoming.sizeBytes, hash, TransferResult.FAILED, e.describe(), actionStart)
            summary.copy(failedFiles = summary.failedFiles + 1)
        }
    }

    /**
     * The copy of [path] that `VERSIONED` keeps before it is replaced, moved rather than held.
     *
     * The bytes go through the same streamed copy as any other file: a target larger than the heap is the case this
     * policy exists for, and reading it into an array here was the last whole-file read in the engines. It is staged
     * beside its own version so a failure halfway leaves no half-written version behind, and the staged file is removed
     * whatever happens.
     */
    private suspend fun keepVersion(pair: SyncPair, target: Backend, path: String, runId: String) {
        val versionPath = Paths.join(VERSIONS_DIR, runId, path)
        val staged = SyncPaths.tempPath(versionPath)
        try {
            copyInto(target, target, path, staged, hasher)
            target.move(staged, versionPath)
        } catch (e: CancellationException) {
            cleanupTemp(target, staged)
            throw e
        } catch (e: Exception) {
            cleanupTemp(target, staged)
            debugLog.warn(TAG, "pair ${pair.id}: could not keep a version of $path", e)
            throw e
        }
    }

    private suspend fun deleteOnTarget(
        pair: SyncPair,
        target: Backend,
        path: String,
        sizeBytes: Long,
        runId: String,
        summary: BackupRunSummary,
    ): BackupRunSummary {
        val actionStart = clock.now()
        return try {
            var next = summary
            manifests.forget(pair.id, PairSide.TARGET, path)
            manifests.forget(pair.id, PairSide.SOURCE, path)
            if (pair.deletionPolicy == DeletionPolicy.VERSIONED) {
                target.move(path, Paths.join(VERSIONS_DIR, runId, path))
                next = next.copy(versionedFiles = next.versionedFiles + 1)
            } else {
                target.delete(path, recursive = false)
            }
            log(pair, TransferDirection.DELETE, path, sizeBytes, null, TransferResult.SUCCESS, null, actionStart)
            next.copy(deletedFiles = next.deletedFiles + 1)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(pair, TransferDirection.DELETE, path, sizeBytes, null, TransferResult.FAILED, e.describe(), actionStart)
            summary.copy(failedFiles = summary.failedFiles + 1)
        }
    }

    /**
     * Records where the source's feed stands, so the next run can ask for what happened since.
     *
     * Done after a scan rather than before, and never at the cost of the run: a feed that cannot name its
     * cursor leaves the pair scanning, which is what it did before this existed.
     */
    private suspend fun rememberCursor(pair: SyncPair, source: Backend) {
        val feed = source.changeFeed ?: return
        try {
            cursors.put(pair.id, PairSide.SOURCE, feed.latestCursor())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TAG, "pair ${pair.id}: could not read the source's feed cursor", e)
        }
    }

    /**
     * Records what both sides hold, from bytes this run already has.
     *
     * Both the upload and the skip record: a skip is the run that has the digest in hand and nothing to write, and it is
     * what heals a manifest that a log compaction or a *Clear history* emptied. The source's own record is what makes
     * the next run cheap — its size and modification time are the two numbers the pre-filter compares before reading
     * anything — so it is written with the source's time and the target's with the target's.
     */
    private suspend fun remember(
        pair: SyncPair,
        path: String,
        digest: FileDigest,
        sourceModifiedAtEpochMillis: Long?,
        targetModifiedAtEpochMillis: Long?,
    ) {
        manifests.record(
            pair.id,
            PairSide.SOURCE,
            path,
            DigestRecords.of(digest = digest, modifiedAtEpochMillis = sourceModifiedAtEpochMillis, clock = clock),
        )
        manifests.record(
            pair.id,
            PairSide.TARGET,
            path,
            DigestRecords.of(digest = digest, modifiedAtEpochMillis = targetModifiedAtEpochMillis, clock = clock),
        )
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
        reason: String? = null,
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
                reason = reason,
            ),
        )
    }

    companion object {
        const val VERSIONS_DIR = SyncPaths.VERSIONS_DIR
        private const val TAG = "BackupEngine"
    }
}
