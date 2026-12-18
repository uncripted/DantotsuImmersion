package ani.dantotsu.immersion

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import ani.dantotsu.util.Logger
import java.util.concurrent.TimeUnit

/**
 * Periodic background worker that enforces TTL + LRU storage caps on cached Nyaa manga/anime
 * chapters and cleans up orphaned torrent pieces so user storage never bloats.
 */
class NyaaCacheCleanupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val freedBytes = NyaaCacheManager.getInstance(applicationContext).enforceStoragePolicy()
            if (freedBytes > 0L) {
                Logger.log("NyaaCacheCleanupWorker: reclaimed ${freedBytes / (1024 * 1024)} MB")
            }
            Result.success()
        } catch (e: Exception) {
            Logger.log("NyaaCacheCleanupWorker error: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "nyaa_cache_cleanup_periodic"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<NyaaCacheCleanupWorker>(24, TimeUnit.HOURS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
