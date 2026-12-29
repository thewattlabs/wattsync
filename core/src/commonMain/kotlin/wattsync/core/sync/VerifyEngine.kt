package wattsync.core.sync

import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import wattsync.core.hash.Hasher
import wattsync.core.log.DebugLog
import wattsync.core.log.NoOpDebugLog
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferLogStore
import wattsync.core.log.TransferResult
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.spi.Backend
import wattsync.core.spi.FileEntry
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.state.DigestManifestStore
import wattsync.core.state.DigestRecord
import wattsync.core.state.PairSide
import wattsync.core.state.VerifyCursor
import kotlin.coroutines.cancellation.CancellationException

/**
 * How far an integrity check looks.
 *
 * Each depth is a strict superset of the evidence the one before it uses, and none substitutes for the next:
 * `STRUCTURE` compares what the listing says, `WITNESS` compares the digest the provider itself declares,
 * `SAMPLE` reads a file's ends, and `FULL` reads every byte. The order is the cost order, and the app offers a
 * depth only where both sides can honour it — see `IntegrityDepth.bytesForFile`, which is the single place the
 * estimate a user is shown comes from.
 */
enum class IntegrityDepth {

    /** Listing against the manifest: presence, size and modification time. Reads no content. */
    STRUCTURE,

    /** The provider's own declared digest against the one this app recorded. Reads no content. */
    WITNESS,

    /** The first and last [VerifyEngine.SAMPLE_BYTES] of each file: truncation and a damaged header. */
    SAMPLE,

    /** Every byte, hashed. The only depth that proves the target is restorable. */
    FULL,
    ;

    /** The bytes this depth reads for one file of [sizeBytes]; zero for the depths that read no content. */
    fun bytesForFile(sizeBytes: Long): Long = when (this) {
        STRUCTURE, WITNESS -> 0
        SAMPLE -> minOf(sizeBytes, 2L * VerifyEngine.SAMPLE_BYTES)
        FULL -> sizeBytes
    }

    /** Whether the depth opens the file at all. */
    val readsContent: Boolean get() = this == SAMPLE || this == FULL
}

/** What one file turned out to be, in the report's vocabulary. */
enum class VerifyOutcome {
    /** The evidence this depth gathers agrees with the manifest. */
    MATCHED,

    /** The listing reports a different size from the one recorded. */
    SIZE_CHANGED,

    /** The listing reports a different modification time from the one recorded. */
    MTIME_CHANGED,

    /** The manifest has a record for a path the listing does not contain. */
    MISSING,

    /** The listing has a file the manifest never recorded: unknown, never "fine". */
    UNRECORDED,

    /** A digest does not agree — the finding this whole engine exists for. */
    MISMATCHED,

    /** The file could not be read or asked about. Not absent, and never counted as a match. */
    UNKNOWN,

    /** `FULL` measured a file the manifest had never seen, and recorded what it found. */
    ADOPTED,
}

data class VerifyRunSummary(
    val depth: IntegrityDepth,
    val examined: Int = 0,
    val matched: Int = 0,
    val sizeChanged: Int = 0,
    val mtimeChanged: Int = 0,
    val missing: Int = 0,
    val unrecorded: Int = 0,
    val mismatched: Int = 0,
    val unknown: Int = 0,
    val adopted: Int = 0,
    val bytesRead: Long = 0,
    /** Bytes the previous partial `FULL` pass had already covered, so the report can say how much is done. */
    val coveredBytesBefore: Long = 0,
    val coveredBytesTotal: Long = 0,
    /** `false` when a budget stopped the pass before the whole side was looked at. */
    val finishedFully: Boolean = true,
) {

    /** Everything that is not a match, including what could not be checked. */
    val differences: Int get() = sizeChanged + mtimeChanged + missing + mismatched + unknown

    fun describe(): String = buildString {
        append("Verify (")
        append(depth.name.lowercase())
        append("): ")
        append("$matched matched")
        if (differences > 0) append(", $differences differ")
        if (unrecorded > 0) append(", $unrecorded not recorded")
        if (adopted > 0) append(", $adopted adopted")
        if (!finishedFully) {
            val covered = coveredBytesBefore + bytesRead
            val total = coveredBytesTotal
            append(", stopped early after ")
            append(covered)
            append(" of ")
            append(total)
            append(" bytes")
        }
    }

    internal operator fun plus(other: VerifyRunSummary): VerifyRunSummary = VerifyRunSummary(
        depth = depth,
        examined = examined + other.examined,
        matched = matched + other.matched,
        sizeChanged = sizeChanged + other.sizeChanged,
        mtimeChanged = mtimeChanged + other.mtimeChanged,
        missing = missing + other.missing,
        unrecorded = unrecorded + other.unrecorded,
        mismatched = mismatched + other.mismatched,
        unknown = unknown + other.unknown,
        adopted = adopted + other.adopted,
        bytesRead = bytesRead + other.bytesRead,
        coveredBytesBefore = coveredBytesBefore + other.coveredBytesBefore,
        coveredBytesTotal = coveredBytesTotal + other.coveredBytesTotal,
        finishedFully = finishedFully && other.finishedFully,
    )

    internal fun withOutcome(outcome: VerifyOutcome, bytes: Long = 0): VerifyRunSummary {
        val next = when (outcome) {
            VerifyOutcome.MATCHED -> copy(matched = matched + 1)
            VerifyOutcome.SIZE_CHANGED -> copy(sizeChanged = sizeChanged + 1)
            VerifyOutcome.MTIME_CHANGED -> copy(mtimeChanged = mtimeChanged + 1)
            VerifyOutcome.MISSING -> copy(missing = missing + 1)
            VerifyOutcome.UNRECORDED -> copy(unrecorded = unrecorded + 1)
            VerifyOutcome.MISMATCHED -> copy(mismatched = mismatched + 1)
            VerifyOutcome.UNKNOWN -> copy(unknown = unknown + 1)
            VerifyOutcome.ADOPTED -> copy(adopted = adopted + 1)
        }
        return next.copy(examined = examined + 1, bytesRead = bytesRead + bytes)
    }
}

/**
 * How much a single pass may spend, so a deep check on a phone is something a person can run.
 *
 * A limit is honoured between files and, on a `FULL` pass, inside one as well: a single file larger than the whole
 * budget would otherwise make the pass unbounded, which is the case a budget exists for. Stopping inside a file does not
 * save the bytes — the next pass has no hash to continue and reads that file from the beginning — so the pass that
 * resumes a file finishes it whatever the budget says, and pays at most one extra read of it.
 */
data class VerifyBudget(
    val maxBytes: Long? = null,
    val maxMillis: Long? = null,
) {
    internal fun exhausted(bytesRead: Long, elapsedMillis: Long): Boolean =
        (maxBytes != null && bytesRead >= maxBytes) || (maxMillis != null && elapsedMillis >= maxMillis)

    companion object {
        val Unlimited = VerifyBudget()
    }
}

/**
 * The integrity check: reads, compares and reports, and does nothing else.
 *
 * It never writes, moves or deletes, which is why it can be run at any depth without touching
 * `DeletionSafety`'s valves and why a wrong answer here costs a false report rather than a lost file. The rule is
 * an invariant (`AGENTS.md` §2.7), not a convention of this class.
 *
 * What it compares against is the digest manifest — the record of what this app wrote — because hashing alone
 * proves nothing: two sides damaged the same way agree perfectly, and a target that never held the right bytes is
 * not a target a comparison with the source can save.
 *
 * The depth decides how much evidence is gathered, and every outcome is reported for what it is: a file that could
 * not be read is [VerifyOutcome.UNKNOWN], never [VerifyOutcome.MISSING]; a file the manifest never saw is
 * [VerifyOutcome.UNRECORDED], never a match.
 */
class VerifyEngine(
    private val hasher: Hasher,
    private val manifests: DigestManifestStore,
    private val logStore: TransferLogStore,
    private val clock: Clock = Clock.System,
    private val debugLog: DebugLog = NoOpDebugLog,
    private val observer: RunObserver = RunObserver.None,
) {

    suspend fun run(
        pair: SyncPair,
        source: Backend,
        target: Backend,
        depth: IntegrityDepth,
        budget: VerifyBudget = VerifyBudget.Unlimited,
    ): VerifyRunSummary {
        val sides = when (pair.mode) {
            SyncMode.BACKUP -> listOf(PairSide.TARGET to target)
            SyncMode.TWO_WAY -> listOf(PairSide.SOURCE to source, PairSide.TARGET to target)
        }
        var summary = VerifyRunSummary(depth = depth)
        for ((side, backend) in sides) {
            summary += verifySide(pair, side, backend, depth, budget)
        }
        debugLog.info(TAG, "pair ${pair.id}: ${summary.describe()}")
        return summary
    }

    private suspend fun verifySide(
        pair: SyncPair,
        side: PairSide,
        backend: Backend,
        depth: IntegrityDepth,
        budget: VerifyBudget,
    ): VerifyRunSummary {
        val sideName = side.name.lowercase()
        val startedAt = clock.now()
        val mark = TimeSource.Monotonic.markNow()
        val listed = try {
            backend.list("")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(pair, sideName, "", 0, null, null, TransferResult.FAILED, "$sideName list failed: ${e.describe()}", startedAt)
            DeletionSafety.requireCompleteScan(sideName, e.describe())
            throw e
        }

        val records = manifests.allForPair(pair.id)[side].orEmpty()
        val files = listed
            .filter { !it.isDirectory && !SyncPaths.isSystemPath(it.path) }
            .sortedBy { it.path }
        val cursor = if (depth == IntegrityDepth.FULL) manifests.cursor(pair.id, side) else null
        val totalBytes = files.sumOf { it.sizeBytes ?: 0L }

        var summary = VerifyRunSummary(
            depth = depth,
            coveredBytesBefore = cursor?.coveredBytes ?: 0L,
            coveredBytesTotal = totalBytes,
        )
        var lastExamined: String? = null
        var stoppedIn: String? = null
        var stoppedAt = 0L
        var stoppedEarly = false

        for (file in files) {
            // The file a stopped pass was inside is the one file this pass does not skip: it is read again from the
            // beginning, and finished whatever the budget says, because a resumed digest has no half to continue from
            // and abandoning it twice would read the same bytes for ever.
            val resuming = cursor != null && file.path == cursor.lastPath && cursor.byteOffset > 0
            if (cursor != null && file.path <= cursor.lastPath && !resuming) continue
            if (budget.exhausted(summary.bytesRead, mark.elapsedNow().inWholeMilliseconds)) {
                stoppedEarly = true
                break
            }
            if (resuming) {
                log(
                    pair = pair,
                    side = sideName,
                    path = file.path,
                    sizeBytes = cursor.byteOffset,
                    plaintextSha256 = null,
                    expectedSha256 = records[file.path]?.sha256,
                    result = TransferResult.PARTIAL,
                    error = "restarted from the beginning: a stopped check keeps no half-digest to continue, " +
                        "so this pass reads the whole file",
                    since = startedAt,
                )
            }
            val record = records[file.path]
            val outcome = examine(
                pair = pair,
                side = side,
                sideName = sideName,
                backend = backend,
                depth = depth,
                file = file,
                record = record,
                startedAt = startedAt,
                summary = summary,
                budget = budget,
                mark = mark,
                finishWhateverItCosts = resuming,
            )
            if (outcome.outcome == null) {
                // Stopped inside the file: no verdict, and the bytes read are not covered ones — the next pass reads
                // them again, so counting them would make the report claim work it will repeat.
                stoppedEarly = true
                stoppedIn = file.path
                stoppedAt = outcome.stoppedAtOffset
                break
            }
            summary = summary.withOutcome(outcome.outcome, outcome.bytesRead)
            lastExamined = file.path
        }

        val listedPaths = files.mapTo(mutableSetOf()) { it.path }
        for ((path, record) in records) {
            if (path in listedPaths) continue
            if (cursor != null && path <= cursor.lastPath) continue
            log(
                pair = pair,
                side = sideName,
                path = path,
                sizeBytes = record.sizeBytes,
                plaintextSha256 = null,
                expectedSha256 = record.sha256,
                result = TransferResult.FAILED,
                error = "$sideName no longer holds this file: recorded at ${record.sizeBytes} bytes",
                since = startedAt,
            )
            summary = summary.withOutcome(VerifyOutcome.MISSING)
        }

        if (depth == IntegrityDepth.FULL) {
            if (stoppedEarly) {
                (stoppedIn ?: lastExamined)?.let { path ->
                    manifests.putCursor(
                        pair.id,
                        side,
                        VerifyCursor(
                            side = sideName,
                            lastPath = path,
                            coveredBytes = summary.coveredBytesBefore + summary.bytesRead,
                            totalBytes = totalBytes,
                            startedAtEpochMillis = startedAt.toEpochMilliseconds(),
                            byteOffset = stoppedAt,
                        ),
                    )
                }
            } else {
                manifests.clearCursor(pair.id, side)
            }
        }

        return if (stoppedEarly) summary.copy(finishedFully = false) else summary
    }

    /**
     * What examining one file produced.
     *
     * A null [outcome] is the file the budget stopped inside: it has no verdict, because half a file is not evidence
     * either way, and the bytes it did read are not counted as covered — the next pass reads them again.
     */
    /**
     * The budget ending a pass inside one file, raised from the byte counter and caught where the file is examined.
     *
     * An exception rather than a return value because the counter runs inside `digestOf`, several frames below the
     * decision, and half a file has to stop the read rather than be noticed afterwards. It carries no stack trace
     * because it is control flow, not a fault.
     */
    private class CheckStopped(val covered: Long) : RuntimeException(null, null, false, false)

    private data class Examined(
        val outcome: VerifyOutcome?,
        val bytesRead: Long = 0,
        val stoppedAtOffset: Long = 0,
    )

    private suspend fun examine(
        pair: SyncPair,
        side: PairSide,
        sideName: String,
        backend: Backend,
        depth: IntegrityDepth,
        file: FileEntry,
        record: DigestRecord?,
        startedAt: Instant,
        summary: VerifyRunSummary,
        budget: VerifyBudget,
        mark: TimeMark,
        finishWhateverItCosts: Boolean,
    ): Examined {
        observer.onFileStarted(file.path, file.sizeBytes)
        return when (depth) {
            IntegrityDepth.STRUCTURE -> Examined(structure(pair, sideName, file, record, startedAt))
            IntegrityDepth.WITNESS -> Examined(witness(pair, side, sideName, backend, file, record, startedAt))
            IntegrityDepth.SAMPLE -> sample(pair, sideName, backend, file, record, startedAt)
            IntegrityDepth.FULL -> full(
                pair = pair,
                sideName = sideName,
                backend = backend,
                file = file,
                record = record,
                startedAt = startedAt,
                budget = budget,
                mark = mark,
                finishWhateverItCosts = finishWhateverItCosts,
            )
        }
    }

    /**
     * Size and modification time against the record, and nothing that needs the file opened.
     *
     * A backend that reports no size or no modification time (a listing without it, a server that kept neither)
     * cannot produce a finding from what it did not say: an absent value is skipped rather than treated as a
     * disagreement, because "the server did not tell me" has never been the same answer as "it changed".
     */
    private suspend fun structure(
        pair: SyncPair,
        sideName: String,
        file: FileEntry,
        record: DigestRecord?,
        startedAt: Instant,
    ): VerifyOutcome {
        if (record == null) {
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, null, TransferResult.PARTIAL, "not recorded: this app has never vouched for this file", startedAt)
            return VerifyOutcome.UNRECORDED
        }
        val size = file.sizeBytes
        if (size != null && size != record.sizeBytes) {
            log(
                pair, sideName, file.path, size, null, record.sha256, TransferResult.FAILED,
                "size is $size bytes, recorded as ${record.sizeBytes}", startedAt,
            )
            return VerifyOutcome.SIZE_CHANGED
        }
        val modified = file.modifiedAtEpochMillis
        if (modified != null && record.modifiedAtEpochMillis != null && modified != record.modifiedAtEpochMillis) {
            log(
                pair, sideName, file.path, size ?: record.sizeBytes, null, record.sha256, TransferResult.FAILED,
                "modification time moved: the listing says $modified, recorded as ${record.modifiedAtEpochMillis}",
                startedAt,
            )
            return VerifyOutcome.MTIME_CHANGED
        }
        log(pair, sideName, file.path, size ?: record.sizeBytes, null, record.sha256, TransferResult.SUCCESS, null, startedAt)
        return VerifyOutcome.MATCHED
    }

    /**
     * The digest the provider declares against the one in the record.
     *
     * The first time a provider's digest is seen it is compared with this app's own digest of the same kind when
     * one is recorded, and only that comparison earns `crossChecked = true`. Comparing a provider's digest with the
     * provider's earlier digest detects a change; it cannot detect a provider that altered both, which is why the
     * flag exists and why `SPECS.md` §13 states the limit.
     *
     * A kind that does not match the record is a kind change, not a mismatch: filen answers BLAKE3 for a file this
     * app wrote and SHA-512 for one another client wrote, and calling the second an error would report damage where
     * only the witness moved.
     */
    private suspend fun witness(
        pair: SyncPair,
        side: PairSide,
        sideName: String,
        backend: Backend,
        file: FileEntry,
        record: DigestRecord?,
        startedAt: Instant,
    ): VerifyOutcome {
        val contentWitness = backend.contentWitness
        if (contentWitness == null) {
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, null, TransferResult.PARTIAL, "this provider declares no digest", startedAt)
            return VerifyOutcome.UNRECORDED
        }
        if (record == null) {
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, null, TransferResult.PARTIAL, "not recorded: this app has never vouched for this file", startedAt)
            return VerifyOutcome.UNRECORDED
        }
        val declared = try {
            contentWitness.digest(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TAG, "pair ${pair.id}: the $sideName witness failed for ${file.path}", e)
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, record.sha256, TransferResult.PARTIAL, "could not read the provider's digest: ${e.describe()}", startedAt)
            return VerifyOutcome.UNKNOWN
        }
        if (declared == null) {
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, record.sha256, TransferResult.PARTIAL, "the provider declares no digest for this file", startedAt)
            return VerifyOutcome.UNRECORDED
        }

        val kindChanged = record.providerDigestKind != null && record.providerDigestKind != declared.kind
        val firstLook = record.providerDigest == null || kindChanged
        if (firstLook) {
            val own = ownDigest(record, declared.kind)
            manifests.record(
                pair.id,
                side,
                file.path,
                record.copy(
                    providerDigest = declared.value,
                    providerDigestKind = declared.kind,
                    crossChecked = own != null && own == declared.value,
                ),
            )
            if (own != null && own != declared.value) {
                log(
                    pair, sideName, file.path, file.sizeBytes ?: 0, declared.value, own, TransferResult.FAILED,
                    "the provider's ${declared.kind.name.lowercase()} is not the digest of what this app wrote",
                    startedAt,
                )
                return VerifyOutcome.MISMATCHED
            }
            log(
                pair, sideName, file.path, file.sizeBytes ?: 0, declared.value, null, TransferResult.PARTIAL,
                if (own == null) "recorded the provider's digest; nothing of this app's computes ${declared.kind.name.lowercase()} yet" else "recorded and cross-checked the provider's digest",
                startedAt,
            )
            return VerifyOutcome.UNRECORDED
        }

        val recorded = record.providerDigest
        if (recorded != declared.value) {
            log(
                pair, sideName, file.path, file.sizeBytes ?: 0, declared.value, null, TransferResult.FAILED,
                "the provider's ${declared.kind.name.lowercase()} has changed since this app wrote the file" +
                    (if (contentWitness.contentDerived) "" else " (a token this provider does not derive from the content)"),
                startedAt,
            )
            return VerifyOutcome.MISMATCHED
        }
        log(pair, sideName, file.path, file.sizeBytes ?: 0, declared.value, null, TransferResult.SUCCESS, null, startedAt)
        return VerifyOutcome.MATCHED
    }

    /**
     * The ends of the file, against the digests recorded when the bytes were last in hand.
     *
     * A truncation and a damaged header are the two failures a few KiB can see, and this depth says so in its own
     * wording rather than implying it looked at the middle.
     */
    private suspend fun sample(
        pair: SyncPair,
        sideName: String,
        backend: Backend,
        file: FileEntry,
        record: DigestRecord?,
        startedAt: Instant,
    ): Examined {
        if (record == null || record.headSha256 == null) {
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, record?.sha256, TransferResult.PARTIAL, "no recorded head or tail: run a full check to record one", startedAt)
            return Examined(VerifyOutcome.UNRECORDED)
        }
        val size = file.sizeBytes ?: record.sizeBytes
        val head = try {
            backend.readRange(file.path, 0, SAMPLE_BYTES.toInt())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debugLog.warn(TAG, "pair ${file.path} sample failed", e)
            log(pair, sideName, file.path, size, null, record.sha256, TransferResult.PARTIAL, "could not read the start of the file: ${e.describe()}", startedAt)
            return Examined(VerifyOutcome.UNKNOWN)
        } ?: run {
            log(pair, sideName, file.path, size, null, record.sha256, TransferResult.PARTIAL, "this provider cannot read a range", startedAt)
            return Examined(VerifyOutcome.UNRECORDED)
        }
        var bytes = head.size.toLong()
        if (hasher.sha256Hex(head) != record.headSha256) {
            log(pair, sideName, file.path, size, hasher.sha256Hex(head), record.headSha256, TransferResult.FAILED, "the first $SAMPLE_BYTES bytes do not match", startedAt)
            return Examined(VerifyOutcome.MISMATCHED, bytes)
        }
        if (record.tailSha256 != null) {
            val offset = (size - SAMPLE_BYTES).coerceAtLeast(0)
            val tail = try {
                backend.readRange(file.path, offset, SAMPLE_BYTES.toInt())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(pair, sideName, file.path, size, null, record.sha256, TransferResult.PARTIAL, "could not read the end of the file: ${e.describe()}", startedAt)
                return Examined(VerifyOutcome.UNKNOWN, bytes)
            } ?: return Examined(VerifyOutcome.UNRECORDED, bytes)
            bytes += tail.size.toLong()
            if (hasher.sha256Hex(tail) != record.tailSha256) {
                log(pair, sideName, file.path, size, hasher.sha256Hex(tail), record.tailSha256, TransferResult.FAILED, "the last $SAMPLE_BYTES bytes do not match", startedAt)
                return Examined(VerifyOutcome.MISMATCHED, bytes)
            }
        }
        log(pair, sideName, file.path, size, null, record.sha256, TransferResult.SUCCESS, null, startedAt)
        return Examined(VerifyOutcome.MATCHED, bytes)
    }

    /**
     * Every byte, hashed and compared — and adopted when the manifest has never seen the path.
     *
     * Adoption is this depth's privilege because this depth measured the file: what it records is what the target
     * holds now, marked `crossChecked = false` so nobody can read it later as a proof that it always did.
     */
    private suspend fun full(
        pair: SyncPair,
        sideName: String,
        backend: Backend,
        file: FileEntry,
        record: DigestRecord?,
        startedAt: Instant,
        budget: VerifyBudget,
        mark: TimeMark,
        finishWhateverItCosts: Boolean,
    ): Examined {
        // The digest is collected as the file goes past: a full check never needs the file, only its hash, and the
        // head and tail slices the record keeps are two small pieces of a buffer it is already reading.
        val checked = try {
            digestOf(backend, file.path, hasher, record?.providerDigestKind) { read ->
                observer.onBytes(file.path, read, file.sizeBytes)
                // A file larger than the budget would make one pass unbounded, so it stops here — except on the pass
                // that resumed it, which finishes what it started rather than reading the same bytes a third time. The
                // listing's size is what says there is more of the file to read: stopping on a file's last byte would be
                // a stop between files wearing an offset, and a listing that reports no size is finished in one pass
                // because "is there more?" cannot be answered.
                val moreToRead = file.sizeBytes == null || read < file.sizeBytes
                if (!finishWhateverItCosts && moreToRead && budget.exhausted(read, mark.elapsedNow().inWholeMilliseconds)) {
                    throw CheckStopped(read)
                }
            }
        } catch (e: CheckStopped) {
            log(
                pair = pair,
                side = sideName,
                path = file.path,
                sizeBytes = e.covered,
                plaintextSha256 = null,
                expectedSha256 = record?.sha256,
                result = TransferResult.PARTIAL,
                error = "stopped after ${e.covered} bytes: the next pass reads this file from the beginning, " +
                    "because a digest has no half to continue from",
                since = startedAt,
            )
            return Examined(outcome = null, stoppedAtOffset = e.covered)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotFoundException) {
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, record?.sha256, TransferResult.FAILED, "the file is gone", startedAt)
            return Examined(VerifyOutcome.MISSING)
        } catch (e: Exception) {
            debugLog.warn(TAG, "pair ${file.path} could not be read for a full check", e)
            log(pair, sideName, file.path, file.sizeBytes ?: 0, null, record?.sha256, TransferResult.PARTIAL, "could not read the file: ${e.describe()}", startedAt)
            return Examined(VerifyOutcome.UNKNOWN)
        }
        val digest = checked.sha256
        if (record == null) {
            manifests.record(
                pair.id,
                sideOf(sideName),
                file.path,
                DigestRecord(
                    sha256 = digest,
                    sizeBytes = checked.sizeBytes,
                    modifiedAtEpochMillis = file.modifiedAtEpochMillis,
                    recordedAtEpochMillis = clock.now().toEpochMilliseconds(),
                    headSha256 = checked.headSha256,
                    tailSha256 = checked.tailSha256,
                ),
            )
            log(pair, sideName, file.path, checked.sizeBytes, digest, null, TransferResult.PARTIAL, "adopted: recorded what is there now, which proves nothing about what was", startedAt)
            return Examined(VerifyOutcome.ADOPTED, checked.sizeBytes)
        }
        if (digest != record.sha256) {
            log(pair, sideName, file.path, checked.sizeBytes, digest, record.sha256, TransferResult.FAILED, "the content hashes to $digest", startedAt)
            return Examined(VerifyOutcome.MISMATCHED, checked.sizeBytes)
        }
        log(pair, sideName, file.path, checked.sizeBytes, digest, record.sha256, TransferResult.SUCCESS, null, startedAt)
        return Examined(VerifyOutcome.MATCHED, checked.sizeBytes)
    }

    private fun ByteArray.head(): ByteArray = if (size <= SAMPLE_BYTES) this else copyOfRange(0, SAMPLE_BYTES)

    private fun ByteArray.tail(): ByteArray = if (size <= SAMPLE_BYTES) this else copyOfRange(size - SAMPLE_BYTES, size)

    private fun ownDigest(record: DigestRecord, kind: ProviderDigestKind): String? = when (kind) {
        ProviderDigestKind.BLAKE3 -> record.blake3Hex
        ProviderDigestKind.SHA512 -> record.sha512Hex
        ProviderDigestKind.SHA256 -> record.sha256
        else -> null
    }

    private fun sideOf(sideName: String): PairSide =
        if (sideName == PairSide.SOURCE.name.lowercase()) PairSide.SOURCE else PairSide.TARGET

    private suspend fun log(
        pair: SyncPair,
        side: String,
        path: String,
        sizeBytes: Long,
        plaintextSha256: String?,
        expectedSha256: String?,
        result: TransferResult,
        error: String?,
        since: Instant,
    ) {
        val now = clock.now()
        logStore.append(
            TransferLogEntry(
                syncPairId = pair.id,
                timestamp = now,
                direction = TransferDirection.VERIFY,
                relativePath = path,
                sizeBytes = sizeBytes,
                plaintextSha256 = plaintextSha256,
                ciphertextSha256 = null,
                result = result,
                errorMessage = error?.let { "$side: $it" },
                durationMillis = (now - since).inWholeMilliseconds,
                expectedSha256 = expectedSha256,
            ),
        )
    }

    companion object {
        /** How much of each end `SAMPLE` reads, and what a record's head and tail digests cover. */
        const val SAMPLE_BYTES = 4096

        private const val TAG = "VerifyEngine"
    }
}
