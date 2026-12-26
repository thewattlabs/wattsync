package wattsync.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import wattsync.core.spi.ValidationException
import wattsync.core.sync.DeletionSafetyException
import wattsync.core.sync.RunAlreadyInProgressException

/**
 * One scheduled run.
 *
 * Three outcomes stop the pair for good — a missing credential, a deletion guard and a validation refusal — and none of
 * them can be fixed by trying again in fifteen minutes, so each is reported to the user instead of being retried into
 * silence. Everything else is retried a bounded number of times and only announced when the attempts are spent.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val pairId = inputData.getString(KEY_PAIR_ID) ?: return Result.failure()
        val services = AppServices.of(applicationContext)
        val pair = services.pairs.load().firstOrNull { it.id == pairId } ?: return Result.failure()
        val runner = PairRunner(services, services.debugLog())
        return try {
            runner.run(pair, owner = RunOwner.SCHEDULED)
            Result.success()
        } catch (e: RunAlreadyInProgressException) {
            Result.success()
        } catch (e: MissingCredentialException) {
            stop(pair, e.message)
        } catch (e: DeletionSafetyException) {
            stop(pair, e.message)
        } catch (e: ValidationException) {
            stop(pair, e.message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (runAttemptCount >= MAX_RETRIES) {
                RunNotifier.notifyRunFailed(
                    applicationContext,
                    pair.id,
                    pair.name,
                    e.message ?: e::class.simpleName ?: "",
                )
                Result.failure()
            } else {
                Result.retry()
            }
        }
    }

    private fun stop(pair: StoredPair, message: String?): Result {
        RunNotifier.notifyRunStopped(applicationContext, pair.id, pair.name, message.orEmpty())
        return Result.failure()
    }

    companion object {
        const val KEY_PAIR_ID = "pairId"
        const val MAX_RETRIES = 5
    }
}
