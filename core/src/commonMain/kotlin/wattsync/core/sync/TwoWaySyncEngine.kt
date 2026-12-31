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
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.ChangePage
import wattsync.core.spi.metadataOrNull
import kotlin.coroutines.cancellation.CancellationException
import wattsync.core.state.ChangeCursorStore
import wattsync.core.state.DigestManifestStore
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.state.FileState
import wattsync.core.state.InMemoryChangeCursorStore
import wattsync.core.state.DigestRecord
import wattsync.core.state.PairSide
import wattsync.core.state.SyncStateStore
import wattsync.core.vault.VaultBackend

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
) {
    fun describe(): String =
        "Two-way: up $uploadedFiles, down $downloadedFiles, deleted $deletedFiles, " +
            "conflicts $conflictFiles, failed $failedFiles"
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

/**
 * Two-way sync, decided from what changed on either side.
 *
 * The engine asks each side's change feed first. With a cursor stored from the previous run, the union of the
 * two pages is the set of paths worth looking at, and each of those paths is probed on both sides — metadata
 * for the absence, a hash for the content — so the same decision table runs on a handful of paths instead of
 * on the whole tree. A run that cannot trust both feeds (no feed, no cursor, a cursor the service refuses, or
 * a page that does not cover its side) scans both sides exactly as it did before, and a run that failed to
 * apply something forgets the cursors so the next one scans.
 *
 * What the feed does not change: a path neither side mentions is left alone, which is the whole saving, and
 * every decision still goes through [decide] and the deletion guards.
 */
class TwoWaySyncEngine(
    private val hasher: Hasher,
    private val logStore: TransferLogStore,
    private val stateStore: SyncStateStore,
    private val clock: Clock = Clock.System,
    private val debugLog: DebugLog = NoOpDebugLog,
    private val cursors: ChangeCursorStore = InMemoryChangeCursorStore(),
    private val manifests: DigestManifestStore = InMemoryDigestManifestStore(),
    private val observer: RunObserver = RunObserver.None,
) {

    suspend fun run(pair: SyncPair, source: Backend, target: Backend): TwoWayRunSummary {
        require(pair.mode == SyncMode.TWO_WAY) { "TwoWaySyncEngine only supports TWO_WAY mode, got ${pair.mode}" }

        val startedAt = clock.now()
        debugLog.info(TWO_WAY_TAG, "two-way run started for pair ${pair.id}")
        val run = Run(pair, source, target, startedAt.toEpochMilliseconds().toString(), startedAt)
        val previous = stateStore.allForPair(pair.id)

        val pages = changesSince(pair, source, target)
        if (pages != null) {
            debugLog.info(
                TWO_WAY_TAG,
                "pair ${pair.id}: deciding ${pages.first.changes.size + pages.second.changes.size} changes " +
                    "instead of scanning both sides",
            )
            val summary = runChanges(run, pair, source, target, previous, pages.first, pages.second)
            finishCursors(pair, summary, pages)
            reportUnreachableDataOnBothSides(pair, source, target)
            return summary
        }

        val summary = runScan(run, pair, source, target, previous)
        if (summary.failedFiles == 0) {
            rememberCursors(pair, source, target)
        } else {
            forgetCursors(pair)
        }
        reportUnreachableDataOnBothSides(pair, source, target)
        return summary
    }

    /**
     * Names vault data directories nothing points at, when the user asked for a debug log.
     *
     * Only then: the check walks the whole `d/` tree and reads a `dir.c9r` per directory, which is a
     * second scan of the vault and not something a scheduled run should pay for silently.
     */
    private suspend fun reportUnreachableDataOnBothSides(pair: SyncPair, source: Backend, target: Backend) {
        if (debugLog === NoOpDebugLog) return
        reportUnreachableData(pair, source, "source")
        reportUnreachableData(pair, target, "target")
    }

    private suspend fun reportUnreachableData(pair: SyncPair, backend: Backend, side: String) {
        val vault = backend as? VaultBackend ?: return
        val unreachable = try {
            vault.unreachableDataDirectories()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TWO_WAY_TAG, "pair ${pair.id}: could not check the $side vault for unreachable data", e)
            return
        }
        if (unreachable.isNotEmpty()) {
            debugLog.warn(
                TWO_WAY_TAG,
                "pair ${pair.id}: the $side vault holds ${unreachable.size} data directories nothing points " +
                    "at (first: ${unreachable.first()}); left in place rather than deleted",
            )
        }
    }

    /**
     * The changes on both sides since the last run, or `null` when this run has to scan.
     *
     * Both sides have to answer: a feed on one side and a scan on the other would compare a delta against a
     * whole tree and read every unchanged path as a change. Each page is also checked for covering its own
     * side, because a partial page would make the paths it omits look untouched.
     */
    private suspend fun changesSince(
        pair: SyncPair,
        source: Backend,
        target: Backend,
    ): Pair<ChangePage, ChangePage>? {
        val sourcePage = pageSince(pair, source, PairSide.SOURCE) ?: return null
        val targetPage = pageSince(pair, target, PairSide.TARGET) ?: return null
        return sourcePage to targetPage
    }

    private suspend fun pageSince(pair: SyncPair, backend: Backend, side: PairSide): ChangePage? {
        val feed = backend.changeFeed ?: return null
        val cursor = cursors.cursor(pair.id, side) ?: return null
        val page = try {
            feed.changes(cursor)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TWO_WAY_TAG, "pair ${pair.id}: the $side change feed refused the stored cursor", e)
            cursors.forget(pair.id, side)
            return null
        }
        return try {
            DeletionSafety.requireCompleteChangeCoverage(side.name.lowercase(), page)
            page
        } catch (e: DeletionSafetyException) {
            debugLog.warn(TWO_WAY_TAG, "pair ${pair.id}: falling back to a scan", e)
            null
        }
    }

    private suspend fun rememberCursors(pair: SyncPair, source: Backend, target: Backend) {
        for ((backend, side) in listOf(source to PairSide.SOURCE, target to PairSide.TARGET)) {
            val feed = backend.changeFeed ?: continue
            try {
                cursors.put(pair.id, side, feed.latestCursor())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debugLog.warn(TWO_WAY_TAG, "pair ${pair.id}: the $side feed cannot name its cursor", e)
            }
        }
    }

    private suspend fun forgetCursors(pair: SyncPair) {
        cursors.forget(pair.id, PairSide.SOURCE)
        cursors.forget(pair.id, PairSide.TARGET)
    }

    private suspend fun finishCursors(
        pair: SyncPair,
        summary: TwoWayRunSummary,
        pages: Pair<ChangePage, ChangePage>,
    ) {
        if (summary.failedFiles == 0) {
            cursors.put(pair.id, PairSide.SOURCE, pages.first.cursor)
            cursors.put(pair.id, PairSide.TARGET, pages.second.cursor)
        } else {
            forgetCursors(pair)
        }
    }

    /**
     * Decides the paths the two pages mention, and nothing else.
     *
     * [previous] is the baseline, and a path the pages name is probed on both sides. A path that fails to read
     * is treated like a failed scan: it is left alone rather than read as an absence.
     *
     * The deletion guards count survivors from the baseline rather than from the tree, because an incremental
     * run does not know how many files there are — that is the cost of not scanning. The count only decides
     * whether a plan looks like a mass deletion, and the baseline is the closest honest answer to it.
     */
    private suspend fun runChanges(
        run: Run,
        pair: SyncPair,
        source: Backend,
        target: Backend,
        previous: Map<String, wattsync.core.state.SideStates>,
        sourcePage: ChangePage,
        targetPage: ChangePage,
    ): TwoWayRunSummary {
        val mentioned = linkedSetOf<String>()
        for (page in listOf(sourcePage, targetPage)) {
            for (change in page.changes) {
                if (SyncPaths.isSystemPath(change.path)) continue
                mentioned += change.path
                if (change is wattsync.core.spi.Change.Moved && !SyncPaths.isSystemPath(change.from)) {
                    mentioned += change.from
                }
            }
        }
        val paths = mentioned.filter { !SyncPaths.isSystemPath(it) }.sorted()

        val sourceStates = mutableMapOf<String, FileState>()
        val targetStates = mutableMapOf<String, FileState>()
        val unknown = mutableSetOf<String>()
        var failed = 0

        for (path in paths) {
            val base = previous[path]
            val sourceNow = try {
                run.snapshot(source, path, base?.source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                run.logReadFailure(path, "source", e)
                unknown += path
                failed++
                continue
            }
            val targetNow = try {
                run.snapshot(target, path, base?.target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                run.logReadFailure(path, "target", e)
                unknown += path
                failed++
                continue
            }
            sourceNow?.let { sourceStates[path] = it }
            targetNow?.let { targetStates[path] = it }
        }

        val decisions = mutableMapOf<String, Decision>()
        for (path in paths) {
            if (path in unknown) continue
            decisions[path] = decide(path, previous[path], sourceStates[path], targetStates[path], pair)
        }

        val deleteOnTarget = decisions.values.count { it.kind == DecisionKind.DELETE_ON_TARGET }
        val deleteOnSource = decisions.values.count { it.kind == DecisionKind.DELETE_ON_SOURCE }
        DeletionSafety.requirePlausiblePlan(
            side = "target",
            deleted = deleteOnTarget,
            surviving = previous.size - deleteOnTarget,
            allowMassDeletion = pair.allowMassDeletion,
        )
        DeletionSafety.requirePlausiblePlan(
            side = "source",
            deleted = deleteOnSource,
            surviving = previous.size - deleteOnSource,
            allowMassDeletion = pair.allowMassDeletion,
        )

        run.summary = run.summary.copy(scannedFiles = paths.size, failedFiles = failed)
        for (path in paths) {
            val decision = decisions[path] ?: continue
            run.apply(path, decision)
        }
        return run.summary
    }

    private suspend fun runScan(
        run: Run,
        pair: SyncPair,
        source: Backend,
        target: Backend,
        previous: Map<String, wattsync.core.state.SideStates>,
    ): TwoWayRunSummary {
        val sourceScan = run.scan(source, previous.mapValues { it.value.source }, "source")
        val targetScan = run.scan(target, previous.mapValues { it.value.target }, "target")

        val unknown = sourceScan.unknown + targetScan.unknown
        val sourceNow = sourceScan.files
        val targetNow = targetScan.files

        val allPaths = (sourceNow.keys + targetNow.keys + previous.keys + unknown)
            .distinct()
            .filter { !SyncPaths.isSystemPath(it) }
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

        /**
         * What the manifest holds, read once and then kept current by every write this run makes.
         *
         * `recordState` needs it to avoid replacing a record with a poorer one, and a stale copy would defeat that as
         * surely as not looking: a copy that recorded head, tail and chunk digests for a path is in here before a later
         * decision about the same path reads it.
         */
        private var stored: MutableMap<PairSide, MutableMap<String, DigestRecord>>? = null

        suspend fun scan(backend: Backend, baseline: Map<String, FileState>, side: String): ScanResult {
            val files = mutableMapOf<String, FileState>()
            val unknown = mutableSetOf<String>()
            var failed = 0
            val entries = try {
                backend.list("")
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
                val base = baseline[entry.path]
                val reusable = base != null && base.exists && base.sha256 != null &&
                    base.sizeBytes == (entry.sizeBytes ?: -1L) &&
                    base.modifiedAtEpochMillis != null &&
                    base.modifiedAtEpochMillis == entry.modifiedAtEpochMillis
                val hash = if (reusable) {
                    base!!.sha256!!
                } else {
                    try {
                        digestOf(backend, entry.path, hasher).sha256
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

        /**
         * What one path looks like right now, on one side, or `null` when it is not a file there.
         *
         * The baseline is reused when the size and modification time still match it, which is what keeps an
         * incremental run from reading every changed file twice; otherwise the content is read and hashed.
         * A directory is absent for this engine's purposes, exactly as it is for [scan].
         */
        suspend fun snapshot(backend: Backend, path: String, baseline: FileState?): FileState? {
            val metadata = backend.metadataOrNull(path) ?: return null
            if (metadata.isDirectory) return null
            val hash = if (reusableHash(metadata.sizeBytes, metadata.modifiedAtEpochMillis, baseline)) {
                baseline!!.sha256!!
            } else {
                digestOf(backend, path, hasher).sha256
            }
            return FileState(true, hash, metadata.sizeBytes, metadata.modifiedAtEpochMillis)
        }

        /**
         * Whether a path changed on the other side between this run reading it and writing over it.
         *
         * Nothing in the vault format can answer this: the content key and header nonce are random
         * per write, so two ciphertexts of one path carry no version to compare. The only evidence
         * left is what the storage layer reports — size and modification time — and it has to be
         * read as late as possible, which is why this runs after the staging write rather than
         * during the scan. It narrows the window; it cannot close it.
         *
         * A backend that cannot answer says no. A false conflict would stop a transfer that had
         * nothing wrong with it, and the caller's own read is the better evidence in that case.
         */
        private suspend fun movedSince(backend: Backend, path: String, expected: FileState?): Boolean {
            val now = try {
                backend.metadataOrNull(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return false
            }
            if (expected == null || !expected.exists) return now != null
            if (now == null || now.isDirectory) return true
            if (now.sizeBytes != expected.sizeBytes) return true
            val expectedAt = expected.modifiedAtEpochMillis
            val nowAt = now.modifiedAtEpochMillis
            return expectedAt != null && nowAt != null && expectedAt != nowAt
        }

        private fun reusableHash(sizeBytes: Long, modifiedAt: Long?, baseline: FileState?): Boolean =
            baseline != null &&
                baseline.exists &&
                baseline.sha256 != null &&
                baseline.sizeBytes == sizeBytes &&
                baseline.modifiedAtEpochMillis != null &&
                baseline.modifiedAtEpochMillis == modifiedAt

        suspend fun logReadFailure(path: String, side: String, error: Exception) {
            log(
                TransferDirection.SKIP,
                path,
                0,
                null,
                TransferResult.FAILED,
                "$side read failed: ${error.describe()}",
                startedAt,
            )
        }

        suspend fun apply(path: String, decision: Decision) {
            if (decision.conflict && decision.note != null) logConflict(path, decision.note)
            var movedUnderUs = false
            when (decision.kind) {
                DecisionKind.UNCHANGED -> {
                    if (decision.repairBaseline && decision.sNow != null && decision.tNow != null) {
                        stateStore.put(pair.id, path, decision.sNow, decision.tNow)
                    }
                    rememberStates(path, decision.sNow, decision.tNow)
                    summary = summary.copy(unchangedFiles = summary.unchangedFiles + 1)
                }
                DecisionKind.DROP_BASELINE -> stateStore.remove(pair.id, path)
                DecisionKind.COPY_TO_TARGET ->
                    if (!applySourceSide(path, decision.sNow, decision.tNow)) movedUnderUs = true
                DecisionKind.COPY_TO_SOURCE ->
                    if (!applyTargetSide(path, decision.sNow, decision.tNow)) movedUnderUs = true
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
                        rememberStates(path, decision.sNow, decision.tNow)
                        summary = summary.copy(unchangedFiles = summary.unchangedFiles + 1)
                    }
                }
                DecisionKind.KEEP_BOTH -> keepBoth(path, decision)
                DecisionKind.MANUAL -> manualSkip(path, decision.reason ?: "manual conflict resolution required")
            }
            if (decision.conflict || movedUnderUs) {
                summary = summary.copy(conflictFiles = summary.conflictFiles + 1)
            }
        }

        private suspend fun keepBoth(path: String, decision: Decision) {
            val sNow = decision.sNow
            val tNow = decision.tNow
            if (sNow == null || tNow == null) {
                manualSkip(path, "keep-both needs a file on both sides")
                return
            }
            observer.onFileStarted(path, tNow.sizeBytes)
            try {
                val conflictPath = Paths.conflictPath(path, runId)
                val saved = copyInto(target, target, path, conflictPath, hasher, target.contentWitness?.kind) { read ->
                    observer.onBytes(path, read, tNow.sizeBytes)
                }
                stateStore.put(
                    pair.id,
                    conflictPath,
                    FileState.Absent,
                    FileState(true, saved.sha256, saved.sizeBytes, tNow.modifiedAtEpochMillis),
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

        /**
         * Records what both sides hold, for a path this run did not read.
         *
         * The digests come from the scan, so a two-way pair's records are written without opening a file twice; the
         * record says nothing about content beyond SHA-256, which is exactly what a scan knows.
         */
        private suspend fun rememberStates(path: String, sNow: FileState?, tNow: FileState?) {
            recordState(PairSide.SOURCE, path, sNow)
            recordState(PairSide.TARGET, path, tNow)
        }

        /**
         * One side's record for a path this run did not read, keeping what a scan cannot produce.
         *
         * A scan knows a digest, a size and a time. A copy records more than that — the head and tail a sample check
         * compares, the chunk digests a resumed check resumes at, and the provider's own digest — and those are not
         * thrown away here when the scan agrees with them: a record that described the same bytes is still the better
         * description of them. Disagreement means the file moved, and then the scan's answer is the only one that is
         * still true.
         */
        private suspend fun recordState(side: PairSide, path: String, state: FileState?) {
            if (state == null || !state.exists || state.sha256 == null) {
                if (state != null && !state.exists) {
                    manifests.forget(pair.id, side, path)
                    stored?.get(side)?.remove(path)
                }
                return
            }
            val scanned = DigestRecords.fromState(state.sha256!!, state.sizeBytes, state.modifiedAtEpochMillis, clock)
            val kept = existing(side, path)?.let { held -> if (held.describesTheSameBytes(scanned)) held else null }
            val record = if (kept == null) {
                scanned
            } else {
                scanned.copy(
                    headSha256 = kept.headSha256,
                    tailSha256 = kept.tailSha256,
                    chunkBytes = kept.chunkBytes,
                    chunkSha256 = kept.chunkSha256,
                    blake3Hex = kept.blake3Hex,
                    sha512Hex = kept.sha512Hex,
                    providerDigest = kept.providerDigest,
                    providerDigestKind = kept.providerDigestKind,
                    crossChecked = kept.crossChecked,
                )
            }
            remember(side, path, record)
        }

        /** Writes one path's record and keeps this run's view of the manifest in step with it. */
        private suspend fun remember(side: PairSide, path: String, record: DigestRecord) {
            manifests.record(pair.id, side, path, record)
            records().getOrPut(side) { mutableMapOf() }[path] = record
        }

        /** What the manifest holds for a path, as this run last left it. */
        private suspend fun existing(side: PairSide, path: String): DigestRecord? = records()[side]?.get(path)

        private suspend fun records(): MutableMap<PairSide, MutableMap<String, DigestRecord>> {
            stored?.let { return it }
            val loaded = mutableMapOf<PairSide, MutableMap<String, DigestRecord>>()
            for ((side, byPath) in manifests.allForPair(pair.id)) loaded[side] = byPath.toMutableMap()
            stored = loaded
            return loaded
        }

        /** Whether a record and a scan describe the same bytes, which is what makes the older evidence still usable. */
        private fun DigestRecord.describesTheSameBytes(scanned: DigestRecord): Boolean =
            sha256 == scanned.sha256 &&
                sizeBytes == scanned.sizeBytes &&
                modifiedAtEpochMillis == scanned.modifiedAtEpochMillis

        /**
         * Records what a copy hashed as it moved, on both sides.
         *
         * The digest is the one the copy computed from the bytes that went past, so neither side is read again to
         * describe them. The provider digest in it was computed in *the target's* kind, which is the one a witness check
         * will compare it in, so both sides carry that value and neither claims a kind it did not compute.
         */
        private suspend fun rememberDigest(
            path: String,
            digest: FileDigest,
            sourceModifiedAt: Long?,
            targetModifiedAt: Long?,
        ) {
            remember(PairSide.SOURCE, path, DigestRecords.of(digest, sourceModifiedAt, clock))
            remember(PairSide.TARGET, path, DigestRecords.of(digest, targetModifiedAt, clock))
        }

        suspend fun applySourceSide(path: String, sNow: FileState?, tNow: FileState?): Boolean {
            if (sNow == null) {
                propagateDelete(path, tNow, target, Side.TARGET)
                return true
            }
            val actionStart = clock.now()
            observer.onFileStarted(path, sNow.sizeBytes)
            val tempPath = SyncPaths.tempPath(path)
            try {
                val copied = copyInto(source, target, path, tempPath, hasher, target.contentWitness?.kind) { read ->
                    observer.onBytes(path, read, sNow.sizeBytes)
                }
                if (movedSince(target, path, tNow)) {
                    cleanupTemp(path, target)
                    log(
                        TransferDirection.CONFLICT,
                        path,
                        copied.sizeBytes,
                        copied.sha256,
                        TransferResult.FAILED,
                        "the target changed after this run read it; wrote nothing so neither version is lost",
                        actionStart,
                    )
                    return false
                }
                target.move(tempPath, path)
                stateStore.put(
                    pair.id,
                    path,
                    FileState(true, copied.sha256, copied.sizeBytes, sNow.modifiedAtEpochMillis),
                    FileState(true, copied.sha256, copied.sizeBytes, null),
                )
                rememberDigest(path, copied, sNow.modifiedAtEpochMillis, null)
                log(TransferDirection.UPLOAD, path, copied.sizeBytes, copied.sha256, TransferResult.SUCCESS, null, actionStart)
                summary = summary.copy(
                    uploadedFiles = summary.uploadedFiles + 1,
                    uploadedBytes = summary.uploadedBytes + copied.sizeBytes,
                )
                return true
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
                return true
            }
        }

        suspend fun applyTargetSide(path: String, sNow: FileState?, tNow: FileState?): Boolean {
            if (tNow == null) {
                propagateDelete(path, sNow, source, Side.SOURCE)
                return true
            }
            val actionStart = clock.now()
            observer.onFileStarted(path, tNow.sizeBytes)
            val tempPath = SyncPaths.tempPath(path)
            try {
                val copied = copyInto(target, source, path, tempPath, hasher, source.contentWitness?.kind) { read ->
                    observer.onBytes(path, read, tNow.sizeBytes)
                }
                if (movedSince(source, path, sNow)) {
                    cleanupTemp(path, source)
                    log(
                        TransferDirection.CONFLICT,
                        path,
                        copied.sizeBytes,
                        copied.sha256,
                        TransferResult.FAILED,
                        "the source changed after this run read it; wrote nothing so neither version is lost",
                        actionStart,
                    )
                    return false
                }
                source.move(tempPath, path)
                stateStore.put(
                    pair.id,
                    path,
                    FileState(true, copied.sha256, copied.sizeBytes, null),
                    FileState(true, copied.sha256, copied.sizeBytes, tNow.modifiedAtEpochMillis),
                )
                log(TransferDirection.DOWNLOAD, path, copied.sizeBytes, copied.sha256, TransferResult.SUCCESS, null, actionStart)
                summary = summary.copy(
                    downloadedFiles = summary.downloadedFiles + 1,
                    downloadedBytes = summary.downloadedBytes + copied.sizeBytes,
                )
                return true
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
                return true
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

internal const val TWO_WAY_TAG = "TwoWaySyncEngine"

internal fun Throwable.describe(): String {
    val message = message
    return if (message.isNullOrBlank()) this::class.simpleName ?: "unknown error" else "$message"
}
