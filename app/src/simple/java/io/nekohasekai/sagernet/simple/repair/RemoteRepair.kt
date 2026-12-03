package io.nekohasekai.sagernet.simple.repair

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import androidx.work.multiprocess.RemoteListenableWorker
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.multiprocess.RemoteWorkerService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.simple.telemetry.RepairRunEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The remote «Починка» (spec `remote-changes` «Удалённая «Починка»», add-proactive-telemetry C7): the same engine and
 * checks as the screen, run without a screen by a one-time job in `:bg`. Only what needs no user: the VPN is never
 * started (the checks through it are not checked when it is off: `vpn_off`), no consent dialog is shown
 * ([RepairEnvironment.mayStartVpn] false); the fixes that help stay, the others are put back as on the screen. The
 * result goes as `repair_run` with trigger `remote`.
 */
object RemoteRepair {

    private const val UNIQUE = "crown-remote-repair"
    private const val KEY_CHANGE = "change"

    /** Queues the run for change [changeId]; false when it could not be queued. Never throws. */
    @JvmStatic
    fun start(changeId: String): Boolean = try {
        val input = Data.Builder()
            .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, app.packageName)
            .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
            .putString(KEY_CHANGE, changeId)
            .build()
        val request = OneTimeWorkRequest.Builder(RemoteRepairWorker::class.java).setInputData(input).build()
        // A run asked for while one runs waits for it (KEEP would lose the second change's run).
        RemoteWorkManager.getInstance(app).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        true
    } catch (e: Exception) {
        Logs.w("remote repair not queued", e)
        false
    }

    /** One headless run (blocking the calling coroutine until it ends). */
    suspend fun run(context: Context, changeId: String) {
        Logs.i("simple repair: remote run for change $changeId started")
        val journal = RepairJournal(
            onRestoreFailed = { entry, e -> Logs.w("simple repair (remote): could not put back ${entry.kind}", e) },
            onSuperseded = { entry -> Logs.i("simple repair (remote): ${entry.kind} changed meanwhile, left as it is") },
            atomically = { block -> SagerDatabase.instance.runInTransaction(Runnable { block() }) },
        )
        val state = { DataStore.serviceState }
        val env = RepairEnvironment(
            vpnConnected = { state() == BaseService.State.Connected },
            serviceOff = { !state().started && state() != BaseService.State.Stopping },
            // No binding to the running service from here: «Сайты через VPN» is not checked by a remote run.
            testConnection = { null },
            requestConsent = { false },
            startVpn = {},
            stopVpn = {},
            // The user's run counts the home screen's state callbacks; here the service's own connects in this process
            // (the same wait, ConnectWatch): a fix's reload is rechecked only on the new core, a start in flight waited for.
            connects = { ServiceConnects.watch.connects },
            awaitConnected = { after, timeoutMs ->
                val since = SystemClock.elapsedRealtime()
                Logs.i("simple repair (remote): waiting for the service to connect (connects so far $after)")
                ServiceConnects.watch.awaitConnected(after, timeoutMs).also { connected ->
                    val took = SystemClock.elapsedRealtime() - since
                    Logs.i("simple repair (remote): service ${if (connected) "connected" else "not connected"} after $took ms")
                }
            },
            mayStartVpn = false,
            canTestConnection = false,
        )
        val checks = DeviceRepairChecks(context, env, journal)
        val engine = RepairEngine(checks, journal)
        val progress = engine.run { }
        val verdict = RepairVerdict.of(progress.results)
        Logs.i("simple repair: remote run for change $changeId finished")
        RepairRunEvent.record(progress.results, verdict, stopped = false, trigger = "remote")
    }
}

/**
 * The connects of the service in `:bg`, for the remote «Починка» (it runs there, with no screen and no service
 * connection). Counted from SimpleHooks.onServiceStarted, which runs on the main thread just before the service sets
 * its state to Connected: the count is posted behind that, so it rises only once the state is Connected, as the home
 * screen counts it. In-memory: a new `:bg` process starts from 0, and a remote run never outlives its process.
 */
object ServiceConnects {
    val watch = ConnectWatch { DataStore.serviceState == BaseService.State.Connected }

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** The service is about to report Connected (on the main thread). */
    @JvmStatic
    fun started() {
        main.post { watch.onConnected() }
    }
}

/** The job of [RemoteRepair], run in `:bg`. */
class RemoteRepairWorker(context: Context, params: WorkerParameters) : RemoteCoroutineWorker(context, params) {
    override suspend fun doRemoteWork(): Result = withContext(Dispatchers.IO) {
        try {
            RemoteRepair.run(applicationContext, inputData.getString("change").orEmpty())
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Logs.w("remote repair failed", e)
        }
        Result.success()
    }
}
