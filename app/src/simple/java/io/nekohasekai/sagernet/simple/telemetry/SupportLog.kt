package io.nekohasekai.sagernet.simple.telemetry

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.appcompat.widget.Toolbar
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.CrashMarker
import io.nekohasekai.sagernet.simple.CrashReport
import io.nekohasekai.sagernet.simple.repair.ReportRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Отправить в поддержку» (spec «Пакет журнала и «Отправить в поддержку»», design D4) for the three places that offer it:
 * the «Журнал» screen ([attachMenu]: the classic `LogcatFragment`, which both interfaces open), «Отправить» of the crash
 * report ([sendCrash]: the dialog and the notification, through `BlankActivity`) and the main button of «Починка»
 * (RepairViewModel). Each first asks [available] (blocking): without an own subscription, without a pair or in a build
 * without a backend address the place works exactly as before (the share sheet).
 *
 * A press builds the bundle in this process ([TelemetryLogs.build]: it becomes the one pending bundle), starts an
 * attempt of the sender in `:bg` and waits for the answer to THIS bundle in `telemetry.db`, at most [WAIT_MS]. The user
 * then sees a toast: the short number, «Отправим, когда появится связь» (no network, no answer yet, kept on 507), «Сервер
 * не принял журнал» (400/403/413/429) or «Не удалось собрать журнал». The work runs in a process-wide scope, not in the
 * screen's: a recreated activity neither loses nor repeats it ([busy] keeps the button inactive meanwhile). If the
 * process dies before the bundle is stored, there is no bundle (nothing to lose); once stored, it goes with the next
 * attempt whatever happens to the process.
 */
object SupportLog {

    /** How long the button waits for the answer: `/v1/sync`, packets of events and the 60 s of the bundle itself. */
    private const val WAIT_MS = 100_000L
    private const val POLL_MS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val busyState = MutableStateFlow(false)

    /** A bundle of a button is being built or waited for in this process. */
    @JvmStatic
    val busy: StateFlow<Boolean> get() = busyState

    /** What the user is told. */
    sealed class Result {
        data class Sent(val number: String) : Result()

        object Later : Result()

        object Refused : Result()

        object Failed : Result()
    }

    /** The bundle can go to support now (else: the old share sheet). Blocking: off the main thread. */
    @JvmStatic
    fun available(): Boolean = Telemetry.configured && TelemetryLogs.available()

    /**
     * Builds and sends a bundle for [reason] in the background; the outcome is a toast, then [done] on the main thread.
     * False when one is already under way in this process (nothing started).
     */
    @JvmStatic
    @JvmOverloads
    fun start(
        context: Context,
        reason: LogReason,
        crash: CrashMarker? = null,
        repair: ((ReportRedactor) -> List<Pair<String, String>>)? = null,
        done: (Result) -> Unit = {},
    ): Boolean {
        if (!busyState.compareAndSet(false, true)) return false
        val app = context.applicationContext
        scope.launch {
            val result = try {
                run(reason, crash, repair)
            } catch (e: Throwable) {
                Log.w(TelemetryQueue.TAG, "support log failed", e)
                Result.Failed
            }
            busyState.value = false
            withContext(Dispatchers.Main) {
                toast(app, result)
                try {
                    done(result)
                } catch (e: Exception) {
                    Log.w(TelemetryQueue.TAG, "support log callback failed", e)
                }
            }
        }
        return true
    }

    private suspend fun run(reason: LogReason, crash: CrashMarker?, repair: ((ReportRedactor) -> List<Pair<String, String>>)?): Result {
        val since = System.currentTimeMillis()
        val built = TelemetryLogs.build(reason, crash = crash, repair = repair) ?: return Result.Failed
        // A run that starts after the bundle is stored (RESTART): a run in its backoff would wait up to 32 min, and one
        // already past step 4 would leave the bundle for the hourly run.
        TelemetryWork.sendNow("log ${reason.wire}", SendTrigger.RESTART)
        if (TelemetryHttp.noNetwork()) return Result.Later
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(POLL_MS)
            when (val outcome = TelemetryQueue.withStore { LogBundles.outcome(it, built.id, since) }) {
                is LogBundles.Outcome.Sent -> return Result.Sent(outcome.logId)
                is LogBundles.Outcome.Refused -> return Result.Refused
                LogBundles.Outcome.Later -> return Result.Later
                LogBundles.Outcome.Waiting, null -> Unit
            }
        }
        return Result.Later
    }

    private fun toast(context: Context, result: Result) {
        val text = when (result) {
            is Result.Sent -> context.getString(R.string.simple_support_sent, result.number)
            Result.Later -> context.getString(R.string.simple_support_later)
            Result.Refused -> context.getString(R.string.simple_support_refused)
            Result.Failed -> context.getString(R.string.simple_support_failed)
        }
        try {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.w(TelemetryQueue.TAG, "support log toast failed", e)
        }
    }

    // ------------------------------------------------------------------------------------------------ the places

    /**
     * The «Журнал» screen (classic `LogcatFragment`, touch point 31; both interfaces open it): an overflow item «Отправить
     * в поддержку», shown only when [available]; inactive while a bundle is under way ([busy]). Its own click listener
     * takes the click before the fragment's menu handler. «Поделиться» and «Сохранить» stay as they are. Never throws.
     */
    @JvmStatic
    fun attachMenu(fragment: Fragment, toolbar: Toolbar?) {
        if (!Telemetry.configured) return
        try {
            val menu = toolbar?.menu ?: return
            val item = menu.add(Menu.NONE, Menu.NONE, Menu.NONE, R.string.simple_support_send)
            item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            item.isVisible = false
            val context = fragment.requireContext().applicationContext
            item.setOnMenuItemClickListener {
                start(context, LogReason.BUTTON)
                true
            }
            val owner = fragment.viewLifecycleOwner
            owner.lifecycleScope.launch {
                item.isVisible = withContext(Dispatchers.IO) { available() }
                busy.collect { item.isEnabled = !it }
            }
        } catch (e: Exception) {
            Log.w(TelemetryQueue.TAG, "support log menu not added", e)
        }
    }

    /**
     * «Отправить» of the crash report (the dialog and the notification open `BlankActivity`, touch point 31): with
     * [available], the bundle of the reported crash (reason `crash`, its `crash_id`) goes to support instead of the
     * share sheet, and true is returned (the activity just finishes); false: the share sheet as before.
     */
    @JvmStatic
    suspend fun sendCrash(context: Context): Boolean {
        if (!Telemetry.configured) return false
        return try {
            val crash = withContext(Dispatchers.IO) { if (available()) CrashReport.lastReported() ?: NO_CRASH else null }
                ?: return false
            // Another bundle under way in this process (a second tap, a press elsewhere): the share sheet, as before.
            if (!start(context, LogReason.CRASH, crash = crash.takeIf { it !== NO_CRASH })) return false
            Toast.makeText(context.applicationContext, R.string.simple_support_started, Toast.LENGTH_SHORT).show()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TelemetryQueue.TAG, "crash log not sent to support", e)
            false
        }
    }

    /** "Available, but the reported crash is not known" (its marker gone): the bundle goes without crash fields. */
    private val NO_CRASH = CrashMarker("", 0L, "", 0)
}
