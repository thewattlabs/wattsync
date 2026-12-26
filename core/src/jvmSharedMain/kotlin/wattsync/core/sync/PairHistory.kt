package wattsync.core.sync

import wattsync.core.log.RunRecordStore
import wattsync.core.log.TransferLogStore
import wattsync.core.state.ChangeCursorStore
import wattsync.core.state.DigestManifestStore
import wattsync.core.state.SyncStateStore

/**
 * Clearing a pair's history means all three records of it: the sync baseline, the transfer log and
 * the run history the dashboard reads.
 *
 * It happens under the pair's run lock because a run reads the baseline at the start and writes it
 * as it goes. Clearing it mid-run leaves that run recording a baseline for files it never compared,
 * and the next run then skips them; the lock also makes the outcome tell the user why nothing was
 * cleared instead of silently doing half of it.
 *
 * The order is deliberate: the baseline first, so the next run is a full sync, then the log and the
 * run history. A failure after the baseline leaves the earlier step done and the later one not,
 * which is the harmless direction — a full re-sync is idempotent, and stale log lines cannot cause
 * a skipped file. The reverse order would leave a cleared log next to a live baseline.
 */
object PairHistory {

    suspend fun clear(
        pairId: String,
        runLock: PairRunLock,
        stateStore: SyncStateStore,
        logStore: TransferLogStore,
        runRecordStore: RunRecordStore,
        cursors: ChangeCursorStore? = null,
        manifests: DigestManifestStore? = null,
    ) {
        runLock.withPairLock(pairId) {
            stateStore.clearForPair(pairId)
            manifests?.clearForPair(pairId)
            logStore.clearForPair(pairId)
            runRecordStore.clearForPair(pairId)
            cursors?.forgetPair(pairId)
        }
    }
}
