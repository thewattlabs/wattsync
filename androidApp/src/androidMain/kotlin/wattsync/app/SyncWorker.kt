package wattsync.app

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import wattsync.core.filen.FilenLoginRejectedException
import wattsync.core.spi.ValidationException
import wattsync.core.sync.DeletionSafetyException
import wattsync.core.sync.RunAlreadyInProgressException

class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    override suspend fun doWork(): Result {
        val pairId = inputData.getString(KEY_PAIR_ID) ?: return Result.failure()
        val pair = PairStore(applicationContext).load().firstOrNull { it.id == pairId }
            ?: return Result.failure()
        promoteToForeground()
        return PairRunner(applicationContext).use { runner ->
            try {
                runner.run(pair)
                Result.success()
            } catch (e: RunAlreadyInProgressException) {
                Result.success()
            } catch (e: MissingCredentialException) {
                Result.failure()
            } catch (e: FilenLoginRejectedException) {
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

    /**
     * WorkManager stops ordinary workers after about ten minutes, which a large sync exceeds, so the
     * run is promoted to a foreground service. The system may refuse the promotion from the
     * background; the run then continues with the shorter budget instead of failing.
     */
    private suspend fun promoteToForeground() {
        try {
            setForeground(foregroundInfo())
        } catch (e: IllegalStateException) {
            Log.w(TAG, "the system refused the foreground promotion; the sync runs with the shorter budget", e)
        }
    }

    private fun foregroundInfo(): ForegroundInfo {
        val notification = SyncNotifications.build(applicationContext, "Scheduled sync running…")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_PAIR_ID = "pairId"
        const val MAX_RETRIES = 5
        private const val NOTIFICATION_ID = 2
        private const val TAG = "wattsync"
    }
}
