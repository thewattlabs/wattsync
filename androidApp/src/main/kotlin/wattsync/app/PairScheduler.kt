package wattsync.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

object PairScheduler {
    private const val MIN_INTERVAL_MINUTES = 15L

    fun schedule(context: Context, pair: StoredPair) {
        val schedule = pair.schedule ?: return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (schedule.requireUnmeteredNetwork) NetworkType.UNMETERED else NetworkType.CONNECTED,
            )
            .setRequiresCharging(schedule.requireCharging)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            schedule.intervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES),
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .setInputData(workDataOf(SyncWorker.KEY_PAIR_ID to pair.id))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            workName(pair.id),
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun cancel(context: Context, pairId: String) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(pairId))
    }

    private fun workName(pairId: String) = "sync-$pairId"
}
