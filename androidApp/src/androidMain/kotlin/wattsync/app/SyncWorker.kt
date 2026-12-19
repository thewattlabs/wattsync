package wattsync.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val pairId = inputData.getString(KEY_PAIR_ID) ?: return Result.failure()
        val pair = PairStore(applicationContext).load().firstOrNull { it.id == pairId }
            ?: return Result.failure()
        return try {
            PairRunner(applicationContext).run(pair)
            Result.success()
        } catch (e: MissingCredentialException) {
            Result.failure()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_PAIR_ID = "pairId"
    }
}
