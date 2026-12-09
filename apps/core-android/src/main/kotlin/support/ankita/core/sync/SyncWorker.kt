package support.ankita.core.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import support.ankita.api.http.OfflineException
import support.ankita.api.http.SessionExpiredException
import java.util.concurrent.TimeUnit

/** What one background sync pass does; each app supplies its own (tech: push queue + pull feed; worker: refresh caches). */
interface SyncAgent {
    /** @return true when done, false to retry later with backoff. */
    suspend fun runOnce(): Boolean
}

/** Implemented by each app's Application so WorkManager can reach the agent without a DI framework. */
interface SyncAgentProvider {
    fun syncAgent(): SyncAgent?
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val agent = (applicationContext as? SyncAgentProvider)?.syncAgent() ?: return Result.success()
        return try {
            if (agent.runOnce()) Result.success() else Result.retry()
        } catch (e: OfflineException) {
            Result.retry()
        } catch (e: SessionExpiredException) {
            Result.success() // nothing to do until the user signs in again
        } catch (e: Exception) {
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val PERIODIC = "ankita-sync-periodic"
        private const val NOW = "ankita-sync-now"

        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Every 30 minutes while connected (WorkManager minimum is 15). */
        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(30, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        /** After a local edit: push as soon as there is a connection. */
        fun kick(context: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
            WorkManager.getInstance(context).cancelUniqueWork(NOW)
        }
    }
}
