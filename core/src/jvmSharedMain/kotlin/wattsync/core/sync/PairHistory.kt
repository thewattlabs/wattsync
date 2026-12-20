package wattsync.core.sync

import wattsync.core.log.TransferLogStore
import wattsync.core.state.SyncStateStore

/**
 * Clearing a pair's history means both halves of it: the sync baseline and the transfer log.
 *
 * It happens under the pair's run lock because a run reads the baseline at the start and writes it
 * as it goes. Clearing it mid-run leaves that run recording a baseline for files it never compared,
 * and the next run then skips them; the lock also makes the outcome tell the user why nothing was
 * cleared instead of silently doing half of it.
 */
object PairHistory {

    suspend fun clear(
        pairId: String,
        runLock: PairRunLock,
        stateStore: SyncStateStore,
        logStore: TransferLogStore,
    ) {
        runLock.withPairLock(pairId) {
            stateStore.clearForPair(pairId)
            logStore.clearForPair(pairId)
        }
    }
}
