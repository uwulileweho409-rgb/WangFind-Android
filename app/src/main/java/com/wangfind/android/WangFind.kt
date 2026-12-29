package com.wangfind.android

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import com.wangfind.android.index.FileIndex
import com.wangfind.android.storage.GrantMonitor
import com.wangfind.android.storage.SourceRuleStore
import com.wangfind.android.storage.SourceRules
import com.wangfind.android.storage.SyncEngine
import com.wangfind.android.storage.UserOptions
import com.wangfind.android.storage.Volumes
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull

/** Process-local index and observer owner. All expensive initialization is lazy. */
class WangFind : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration by lazy {
        Configuration.Builder().setMinimumLoggingLevel(Log.ERROR).build()
    }
    /** Load the small, private source registry before any provider or scanner uses FileFacts. */
    override fun onCreate() {
        super.onCreate()
        // A malformed registry must not crash startup or overwrite its saved bytes. The
        // store marks the last valid snapshot unreadable; the sync engine preserves
        // existing source metadata and retries when storage becomes readable again.
        runCatching { SourceRuleStore(this).load() }.onFailure { SourceRules.markRegistryUnreadable() }
    }

    val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val documents by lazy { com.wangfind.android.storage.DocumentRegistry(this) }
    internal val tasks by lazy { com.wangfind.android.jobs.OperationQueue(this) }
    internal val readiness by lazy {
        com.wangfind.android.storage.FileReadiness(index, contentResolver::query)
    }
    val options by lazy { UserOptions(this) }
    val index by lazy { FileIndex(this) }
    val sync by lazy { SyncEngine(this, processScope, index, options) }

    internal val storageGrants by lazy {
        GrantMonitor(this) { tasks.invalidateAccess() }.also { monitor ->
            processScope.coroutineContext.job.invokeOnCompletion { monitor.close() }
        }
    }

    internal val maintenance by lazy {
        MaintenanceGate(processScope, { Volumes.granted(this) }, ::reconcileMaintenance)
    }

    private suspend fun reconcileMaintenance(granted: Boolean) {
        val work = WorkManager.getInstance(this)
        if (granted) {
            val constraints = Constraints.Builder().setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true).build()
            val request = PeriodicWorkRequestBuilder<SupplementWorker>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            work.enqueueUniquePeriodicWork("wangfind-verify", ExistingPeriodicWorkPolicy.KEEP, request).await()
        } else {
            work.cancelUniqueWork("wangfind-verify").await()
        }
    }
}

class SupplementWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as WangFind
        if (!Volumes.granted(app)) {
            app.maintenance.update(false, fromWorker = true)
            return Result.success()
        }
        return try {
            val completed = withTimeoutOrNull(8 * 60_000L) {
                app.sync.deferred()
                true
            } ?: false
            if (!completed && runAttemptCount < 1) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 1) Result.retry() else Result.failure()
        }
    }
}
