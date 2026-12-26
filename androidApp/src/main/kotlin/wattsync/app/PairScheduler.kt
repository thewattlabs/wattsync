package wattsync.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * What a pair asks a scheduler for, as data.
 *
 * The scheduling decision is separated from `WorkManager` for the reason the run record is separated from the run: a
 * check that fires when it was not asked to, or does not fire when it was, is not something to find out on a device.
 * [PairScheduler] turns this into requests; the tests read it.
 */
data class VerifyPlan(
    /** The period the check repeats at, already clamped to a period `WorkManager` accepts. */
    val intervalDays: Long,
    /** The pair's own network rule, which a check inherits rather than re-declares. */
    val requireUnmeteredNetwork: Boolean,
    /** The pair's own charging rule, for the same reason. */
    val requireCharging: Boolean,
)

/**
 * The periodic work a pair owns: one transfer, and — when the pair asks for it — one integrity check.
 *
 * The check is a second unique request rather than a second duty of `SyncWorker`, because the two have different
 * answers to a failure: a transfer that cannot run is the user's problem every period, and a check that finds nothing
 * says nothing at all. Keeping them apart also means a check cancelled by turning the interval off cannot disturb the
 * transfer's own schedule.
 */
object PairScheduler {

    fun apply(context: Context, pair: StoredPair) {
        if (pair.scheduled) schedule(context, pair) else cancel(context, pair.id)
    }

    fun schedule(context: Context, pair: StoredPair) {
        val schedule = pair.schedule ?: return
        if (!pair.enabled) return
        RunNotifier.ensureChannel(context)
        val constraints = constraints(schedule)
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            schedule.intervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES),
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .setInputData(workDataOf(SyncWorker.KEY_PAIR_ID to pair.id))
            .build()
        val manager = WorkManager.getInstance(context)
        manager.enqueueUniquePeriodicWork(
            workName(pair.id),
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
        val plan = verifyPlan(pair)
        if (plan == null) {
            manager.cancelUniqueWork(verifyWorkName(pair.id))
            return
        }
        val verifyRequest = PeriodicWorkRequestBuilder<VerifyWorker>(plan.intervalDays, TimeUnit.DAYS)
            .setConstraints(constraints)
            .setInputData(workDataOf(VerifyWorker.KEY_PAIR_ID to pair.id))
            .build()
        manager.enqueueUniquePeriodicWork(
            verifyWorkName(pair.id),
            ExistingPeriodicWorkPolicy.UPDATE,
            verifyRequest,
        )
    }

    fun cancel(context: Context, pairId: String) {
        val manager = WorkManager.getInstance(context)
        namesFor(pairId).forEach { name -> manager.cancelUniqueWork(name) }
    }

    /**
     * The integrity check this pair asks for, or `null` when it asks for none.
     *
     * A paused pair asks for nothing: its schedule is kept so resuming is a flag, and a check that kept firing on a
     * paused pair would be the app doing work the user turned off.
     */
    fun verifyPlan(pair: StoredPair): VerifyPlan? {
        if (!pair.enabled) return null
        val schedule = pair.schedule ?: return null
        val days = schedule.verifyIntervalDays ?: return null
        return VerifyPlan(
            intervalDays = days.coerceAtLeast(MIN_VERIFY_INTERVAL_DAYS),
            requireUnmeteredNetwork = schedule.requireUnmeteredNetwork,
            requireCharging = schedule.requireCharging,
        )
    }

    private fun constraints(schedule: wattsync.core.model.Schedule): Constraints = Constraints.Builder()
        .setRequiredNetworkType(
            if (schedule.requireUnmeteredNetwork) NetworkType.UNMETERED else NetworkType.CONNECTED,
        )
        .setRequiresCharging(schedule.requireCharging)
        .build()

    fun workName(pairId: String) = "sync-$pairId"

    fun verifyWorkName(pairId: String) = "verify-$pairId"

    /** Every unique work name a pair owns, which is what cancelling a pair has to remove. */
    fun namesFor(pairId: String) = listOf(workName(pairId), verifyWorkName(pairId))
}
