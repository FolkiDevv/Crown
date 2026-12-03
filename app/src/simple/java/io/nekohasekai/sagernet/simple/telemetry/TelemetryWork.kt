package io.nekohasekai.sagernet.simple.telemetry

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkQuery
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import androidx.work.multiprocess.RemoteListenableWorker
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.multiprocess.RemoteWorkerService
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The one sender as WorkManager work (design D6, spec «Отправитель и триггеры отправки»): a periodic job once an hour on
 * any network and a one-time "send now" (unique; a trigger keeps or replaces it by [SendPolicy]), both run by
 * [TelemetryWorker] in `:bg` (RemoteWorkerService);
 * a failed one-time run is retried after 1, 2, 4 … 32 minutes, then the periodic job takes over. Triggers: an own
 * subscription appearing ([onTelemetryOn]), the farewell starting ([onTelemetryOff]), any screen of either interface
 * coming to the foreground more than a minute after the last attempt ([installForegroundTrigger]), 500 events queued
 * ([queueTrigger]). No send on VPN connect. Nothing runs in a build without a backend address. Never throws.
 */
object TelemetryWork {

    const val PERIODIC = "CrownTelemetry"
    const val SEND_NOW = "CrownTelemetrySend"

    private const val KEY_KIND = "kind"
    private const val KIND_PERIODIC = "periodic"
    private const val KIND_ONCE = "once"

    /** One-time runs that may retry (1+2+4+8+16+32 minutes); the next delay would pass an hour. */
    const val MAX_RETRIES = 6

    /** The queue size that triggers a send (spec). */
    const val QUEUE_TRIGGER = 500

    private val constraints: Constraints
        get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    private fun input(kind: String): Data = Data.Builder()
        // The worker runs in the :bg process (RemoteWorkerService), like the other background jobs of Crown.
        .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, SagerNet.application.packageName)
        .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
        .putString(KEY_KIND, kind)
        .build()

    private fun manager(): RemoteWorkManager = RemoteWorkManager.getInstance(SagerNet.application)

    /**
     * The hourly job; KEEP, so a running period is not restarted. Its first run is an hour after it is registered: the
     * moment of registering already has its own one-time attempt ("telemetry on", the farewell, a foreground start),
     * and a periodic run at once would be a second `/v1/sync` right after it.
     */
    @JvmStatic
    fun ensurePeriodic() {
        if (!Telemetry.configured) return
        run("periodic") {
            val request = PeriodicWorkRequest.Builder(TelemetryWorker::class.java, 1, TimeUnit.HOURS)
                .setInitialDelay(1, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setInputData(input(KIND_PERIODIC))
                .build()
            manager().enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    /**
     * A one-time attempt soon (network required). [after]: the farewell start, which replaces even a running attempt
     * ([SendTrigger.RESTART]); otherwise an attempt that is due ([SendTrigger.DUE]).
     */
    @JvmStatic
    @JvmOverloads
    fun sendNow(reason: String, after: Boolean = false) = sendNow(reason, if (after) SendTrigger.RESTART else SendTrigger.DUE)

    /**
     * A one-time attempt soon (network required); what it does to the one already there is [SendPolicy.choose]: a due
     * trigger is not swallowed by a run waiting in its backoff (design D6).
     */
    @JvmStatic
    fun sendNow(reason: String, trigger: SendTrigger) {
        if (!Telemetry.configured) return
        if (trigger != SendTrigger.DUE) {
            // Only a due trigger depends on the state of the work.
            enqueue(reason, SendPolicy.choose(trigger, SendWork.NONE))
            return
        }
        run("send now ($reason)") {
            val infos = manager().getWorkInfos(WorkQuery.fromUniqueWorkNames(listOf(SEND_NOW)))
            infos.addListener({
                val work = try {
                    SendPolicy.view(infos.get().map { it.state to it.runAttemptCount })
                } catch (e: Throwable) {
                    SendWork.NONE
                }
                enqueue(reason, SendPolicy.choose(trigger, work))
            }, TelemetryQueue.executor)
        }
    }

    private fun enqueue(reason: String, choice: SendPolicy.Choice) {
        run("send now ($reason)") {
            val request = OneTimeWorkRequest.Builder(TelemetryWorker::class.java)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInputData(input(KIND_ONCE))
                .build()
            val policy = if (choice == SendPolicy.Choice.REPLACE) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            manager().enqueueUniqueWork(SEND_NOW, policy, request)
            if (choice == SendPolicy.Choice.REPLACE) Log.i(TelemetryQueue.TAG, "send now ($reason): replaces the run there")
        }
    }

    @JvmStatic
    fun cancelPeriodic() {
        if (!Telemetry.configured) return
        run("cancel") { manager().cancelUniqueWork(PERIODIC) }
    }

    private inline fun run(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "telemetry work not scheduled: $what", e)
        }
    }

    // ------------------------------------------------------------------------------------------------ triggers

    /** Telemetry went on (TelemetrySwitch): the hourly job and one attempt now. */
    @JvmStatic
    fun onTelemetryOn() {
        ensurePeriodic()
        sendNow("telemetry on")
    }

    /**
     * Telemetry went off: the Прощальная отправка starts. Its `farewell` event is queued (the one event written while
     * off) and an attempt runs as soon as there is a network; the hourly job stays until the farewell ends.
     */
    @JvmStatic
    fun onTelemetryOff() {
        try {
            val event = TelemetryQueue.event(TelemetrySender.TYPE_FAREWELL)
            val queued = TelemetryQueue.withStore { SenderState.queueFarewell(it, event.queued()) }
            Log.i(TelemetryQueue.TAG, "farewell starts (event queued: $queued)")
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "farewell event not queued", e)
        }
        ensurePeriodic()
        sendNow("farewell", after = true)
    }

    /** Process start of UI or `:bg` (after the reconciliation): the hourly job exists while telemetry or a farewell runs. */
    @JvmStatic
    fun onProcessStart() {
        val now = System.currentTimeMillis()
        val state = TelemetryQueue.withStore { store ->
            // A farewell that could not finish in 7 days (no network all along) ends here, without sending.
            val expired = SenderState.farewellPending(store) && SenderState.farewellExpired(store, now) && SenderState.endFarewell(store)
            // This version's name and core, for its queued events if an update comes before they are sent.
            if (store.enabled()) {
                SenderState.rememberVersion(store, BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_NAME, TelemetrySender.coreRef())
            }
            Triple(store.enabled(), SenderState.farewellPending(store), expired)
        } ?: return
        if (state.third) {
            Log.i(TelemetryQueue.TAG, "farewell over 7 days: cleared")
            cancelPeriodic()
            TelemetryLogs.cleanFiles(graceMs = 0)
        } else if (SendPolicy.periodicOnStart(TelemetryQueue.process, state.first, state.second)) {
            ensurePeriodic()
        }
    }

    private val lastCountTrigger = AtomicLong(0)

    /**
     * An event was just queued in [store] (inside the queue's lock): whether [QUEUE_TRIGGER] events are waiting and no
     * such trigger fired from this process within a minute, and no `Retry-After` holds sending. The caller sends
     * ([sendNow]) after the lock is released.
     */
    @JvmStatic
    fun queueTrigger(store: TelemetryStore): Boolean {
        if (store.size().first < QUEUE_TRIGGER) return false
        if (SenderState.mustWait(store, System.currentTimeMillis())) return false
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastCountTrigger.get()
        if (last != 0L && now - last < SenderState.FOREGROUND_GAP_MS) return false
        return lastCountTrigger.compareAndSet(last, now)
    }

    private val foreground = SendPolicy.Foreground()

    /**
     * UI process: a screen of either interface coming to the foreground starts an attempt if the last one was over a
     * minute ago (a rotation is no coming to the foreground). Registered once at the UI process start (synchronously,
     * so the first screen is seen).
     */
    @JvmStatic
    fun installForegroundTrigger(application: Application) {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (foreground.started()) onForeground()
            }

            override fun onActivityStopped(activity: Activity) {
                foreground.stopped(activity.isChangingConfigurations)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun onForeground() {
        try {
            TelemetryQueue.executor.execute {
                val due = TelemetryQueue.withStore { store ->
                    (store.enabled() || SenderState.farewellPending(store)) &&
                        SenderState.foregroundDue(store, System.currentTimeMillis()) &&
                        !SenderState.mustWait(store, System.currentTimeMillis())
                } ?: false
                if (due) sendNow("foreground")
            }
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "foreground trigger not run", e)
        }
    }
}

/** The worker of [TelemetryWork], run in `:bg`. */
class TelemetryWorker(context: Context, params: WorkerParameters) : RemoteCoroutineWorker(context, params) {

    override suspend fun doRemoteWork(): Result = withContext(Dispatchers.IO) {
        val periodic = inputData.getString("kind") == "periodic"
        val next = try {
            TelemetrySender.attempt(if (periodic) "periodic" else "once #$runAttemptCount").next
        } catch (e: Throwable) {
            TelemetrySender.Next.RETRY
        }
        when {
            next == TelemetrySender.Next.DONE || periodic -> Result.success()
            // 1, 2, 4, 8, 16, 32 minutes; then the hourly job goes on (spec: pause 1 min -> 1 h).
            runAttemptCount < TelemetryWork.MAX_RETRIES -> Result.retry()
            else -> Result.success()
        }
    }
}
