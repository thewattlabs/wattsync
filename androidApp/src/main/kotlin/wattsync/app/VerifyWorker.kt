package wattsync.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import wattsync.core.spi.ValidationException
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.sync.VerifyRunSummary

/** What a scheduled check decided to do with its period. */
enum class VerifyAttempt {
    /** The period is spent: a clean pass, a finding that was announced, or a pair that was busy. */
    DONE,

    /** Nothing was learned, and the next attempt may. */
    RETRY,

    /** The pair cannot be checked until someone changes it, so the period is not retried into silence. */
    FAILED,
}

/**
 * What one scheduled check needs from the rest of the app.
 *
 * It exists so the decisions — what is announced, what is retried, what is left alone — can be made without a device,
 * which is where a notification nobody expected would otherwise be found.
 */
interface VerifyStep {
    suspend fun run(): VerifyRunSummary
    fun notifyDamage(differences: Int)
    fun notifyStopped(reason: String)
    fun notifyFailed(reason: String)
}

/**
 * One scheduled integrity check.
 *
 * A check is worth scheduling because its finding is a file that will not restore, and a finding nobody is looking at
 * is the only case where the notification is the whole feature. So a pass that finds differences announces them, a
 * clean pass says nothing (the reason `SPECS.md` §13 gives for successful runs), a pair that cannot be opened stops
 * with one message, and a check that collided with a running transfer simply waits for its next period.
 */
class VerifyWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val pairId = inputData.getString(KEY_PAIR_ID) ?: return Result.failure()
        val services = AppServices.of(applicationContext)
        val pair = services.pairs.load().firstOrNull { it.id == pairId } ?: return Result.failure()
        val step = DeviceVerifyStep(applicationContext, services, pair)
        return when (attempt(step, runAttemptCount)) {
            VerifyAttempt.DONE -> Result.success()
            VerifyAttempt.RETRY -> Result.retry()
            VerifyAttempt.FAILED -> Result.failure()
        }
    }

    /**
     * The decisions, as one function.
     *
     * [attemptNumber] is `WorkManager`'s retry count, and it only bounds the case that could be transient: an exception
     * that is neither a refusal nor a collision is retried the same number of times `SyncWorker` retries, and then
     * announced, because a check that quietly gives up is a check the user believes ran.
     */
    companion object {
        const val KEY_PAIR_ID = "verifyPairId"
        const val MAX_RETRIES = 5

        suspend fun attempt(step: VerifyStep, attemptNumber: Int): VerifyAttempt = try {
            val summary = step.run()
            if (summary.differences > 0) step.notifyDamage(summary.differences)
            VerifyAttempt.DONE
        } catch (e: RunAlreadyInProgressException) {
            VerifyAttempt.DONE
        } catch (e: MissingCredentialException) {
            step.notifyStopped(e.message.orEmpty())
            VerifyAttempt.FAILED
        } catch (e: ValidationException) {
            step.notifyStopped(e.message.orEmpty())
            VerifyAttempt.FAILED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attemptNumber >= MAX_RETRIES) {
                step.notifyFailed(e.message ?: e::class.simpleName.orEmpty())
                VerifyAttempt.FAILED
            } else {
                VerifyAttempt.RETRY
            }
        }
    }
}

/**
 * The check a worker actually runs, and the notification that follows it.
 *
 * The depth is the pair's stored one, or the depth the sheet would have offered first: a scheduled check must never run
 * at a depth the pair cannot honour, because that is a check that reports `UNRECORDED` for a reason the user never
 * chose.
 */
private class DeviceVerifyStep(
    private val context: Context,
    private val services: AppServices,
    private val pair: StoredPair,
) : VerifyStep {

    override suspend fun run(): VerifyRunSummary =
        PairRunner(services, services.debugLog()).verify(pair, depth(), owner = RunOwner.SCHEDULED)

    override fun notifyDamage(differences: Int) = RunNotifier.notifyVerifyFoundDamage(
        context,
        pair.id,
        pair.name,
        differences,
    )

    override fun notifyStopped(reason: String) = RunNotifier.notifyRunStopped(context, pair.id, pair.name, reason)

    override fun notifyFailed(reason: String) = RunNotifier.notifyRunFailed(context, pair.id, pair.name, reason)

    private suspend fun depth(): IntegrityDepth {
        pair.verifyDepth?.let { return it }
        val records = services.digests.allForPair(pair.id).values.flatMap { it.values }
        val options = verifyOptions(pair, records.size, records.sumOf { it.sizeBytes })
        return preselectedDepth(options)
    }
}
