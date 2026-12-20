package wattsync.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import wattsync.core.spi.ValidationException
import wattsync.core.sync.DeletionSafetyException
import wattsync.core.sync.RunAlreadyInProgressException

class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val pairId = inputData.getString(KEY_PAIR_ID) ?: return Result.failure()
        val services = AppServices.of(applicationContext)
        val pair = services.pairs.load().firstOrNull { it.id == pairId }
            ?: return Result.failure()
        return PairRunner(services, services.debugLog()).use { runner ->
            try {
                runner.run(pair)
                Result.success()
            } catch (e: RunAlreadyInProgressException) {
                Result.success()
            } catch (e: MissingCredentialException) {
                Result.failure()
            } catch (e: DeletionSafetyException) {
                Result.failure()
            } catch (e: ValidationException) {
                Result.failure()
            } catch (e: Exception) {
                if (runAttemptCount >= MAX_RETRIES) Result.failure() else Result.retry()
            }
        }
    }

    companion object {
        const val KEY_PAIR_ID = "pairId"
        const val MAX_RETRIES = 5
    }
}
