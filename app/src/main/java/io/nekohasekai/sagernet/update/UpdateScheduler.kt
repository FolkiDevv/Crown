package io.nekohasekai.sagernet.update

import android.content.Context
import androidx.preference.PreferenceDataStore
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import androidx.work.multiprocess.RemoteListenableWorker
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.multiprocess.RemoteWorkerService
import com.google.common.util.concurrent.ListenableFuture
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The Android-only daily update check (updateCheckAuto): a notification when a newer release exists. */
object UpdateScheduler : OnPreferenceDataStoreChangeListener {

    private const val WORK_NAME = "UpdateCheck"
    private val scheduling = Mutex()

    fun start() {
        DataStore.configurationStore.registerChangeListener(this)
        schedule(keepExisting = true)
    }

    // Both interfaces write the same store. Only act after the write is visible to :bg.
    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == Key.UPDATE_CHECK_AUTO) schedule(keepExisting = false)
        if (key == Key.UPDATE_CHECK_AUTO || key == SettingsRegistry.UPDATE_WIFI || key == Key.UPDATE_SKIPPED_VERSION_CODE ||
            key == SettingsRegistry.ALLOW_BETA_UPDATE.key) {
            runOnDefaultDispatcher {
                try {
                    UpdateCache.settingsChanged()
                } catch (e: Exception) {
                    Logs.w("UpdateScheduler: cannot refresh prefetch", e)
                }
            }
        }
    }

    private fun schedule(keepExisting: Boolean) {
        runOnDefaultDispatcher {
            try {
                scheduling.withLock { scheduleDaily(keepExisting) }
            } catch (e: Exception) {
                Logs.w("UpdateScheduler: scheduling failed", e)
            }
        }
    }

    private suspend fun scheduleDaily(keepExisting: Boolean) {
        val workManager = RemoteWorkManager.getInstance(app)
        if (!BuildConfig.IN_APP_UPDATER || !DataStore.updateCheckAuto) {
            workManager.cancelUniqueWork(WORK_NAME).await()
            return
        }
        val request = PeriodicWorkRequest.Builder(CheckTask::class.java, 1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(
                // Runs in the :bg process like the other workers.
                Data.Builder()
                    .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, app.packageName)
                    .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
                    .build()
            )
            .build()
        val policy = if (keepExisting) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.UPDATE
        workManager.enqueueUniquePeriodicWork(WORK_NAME, policy, request).await()
    }

    internal suspend fun cancelPrefetch(key: String) {
        RemoteWorkManager.getInstance(app).cancelUniqueWork("UpdatePrefetch-$key").await()
    }

    internal suspend fun enqueue(offer: UpdateChecker.Offer) {
        if (!UpdatePolicy.allows(offer)) return
        val request = OneTimeWorkRequest.Builder(UpdatePrefetch::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresStorageNotLow(true).build())
            .setInputData(Data.Builder()
                .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, app.packageName)
                .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
                .putString("offer", offer.key)
                .build())
            .build()
        RemoteWorkManager.getInstance(app).enqueueUniqueWork(
            "UpdatePrefetch-${offer.key}", ExistingWorkPolicy.KEEP, request
        ).await()
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener({
            try {
                cont.resume(get())
            } catch (e: Throwable) {
                cont.resumeWithException(e)
            }
        }, { it.run() })
    }

    class CheckTask(appContext: Context, params: WorkerParameters) : RemoteCoroutineWorker(appContext, params) {
        override suspend fun doRemoteWork(): Result {
            if (!BuildConfig.IN_APP_UPDATER || !DataStore.updateCheckAuto) return Result.success()
            withContext(Dispatchers.IO) { UpdateCache.check(UpdateCache.Check.SCHEDULED) }
            return Result.success()
        }
    }
}
