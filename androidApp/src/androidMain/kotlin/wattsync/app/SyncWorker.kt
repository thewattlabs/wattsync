package wattsync.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import wattsync.core.secrets.AndroidKeystoreSecretStore

fun secretKey(pairId: String) = "webdav-password:$pairId"

class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val pairId = inputData.getString(KEY_PAIR_ID) ?: return Result.failure()
        val pair = PairStore(applicationContext).load().firstOrNull { it.id == pairId }
            ?: return Result.failure()
        val secretStore = AndroidKeystoreSecretStore(applicationContext)
        val password = pair.username?.let { secretStore.get(secretKey(pair.id)) }
        if (pair.username != null && password == null) {
            return Result.failure()
        }
        return try {
            PairRunner(applicationContext).run(pair, password)
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_PAIR_ID = "pairId"
    }
}
