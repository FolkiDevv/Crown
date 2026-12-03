package io.nekohasekai.sagernet.simple.telemetry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File

/**
 * DEBUG BUILDS ONLY (source set `src/simple/debug`, never in a release APK): the Пакет журнала (C8) from adb. Exported
 * but guarded by `android.permission.DUMP` (the adb shell holds it, no app can get it). [TelemetryProbeLogReceiver] runs
 * in the UI process, [TelemetryProbeLogBgReceiver] in `:bg`:
 *
 * ```
 * adb shell am broadcast -n dev.folki.crown.debug/io.nekohasekai.sagernet.simple.telemetry.TelemetryProbeLogReceiver \
 *     --es op log_build [--es reason button|crash|repair|remote]
 * ```
 * ops: `log_build` (builds a bundle now in this process and makes it the pending one; prints its id, the file's path
 * and size, never its content: pull the file with `run-as` to read it), `log_pending` (the pending bundle's metadata and
 * the last answer), `log_remote --es change <uuid>` (the remote action «прислать журнал» as C7 calls it, in `:bg`),
 * `log_drop` (forgets the pending bundle and deletes its file). Building takes seconds: it runs on its own thread and
 * the answer is a `CrownTelemetry` logcat line `probe log …`.
 */
open class TelemetryProbeLogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val op = intent.getStringExtra("op") ?: "log_pending"
        Thread({
            val answer = try {
                run(op, intent)
            } catch (e: Throwable) {
                "error: $e"
            }
            Log.i(TelemetryQueue.TAG, "probe log[${TelemetryQueue.process}] $op: $answer")
        }, "crown-telemetry-probe-log").start()
    }

    private fun run(op: String, intent: Intent): String {
        if (!Telemetry.configured) return "no telemetry in this build"
        return when (op) {
            "log_build" -> {
                val reason = LogReason.of(intent.getStringExtra("reason")) ?: LogReason.BUTTON
                val built = TelemetryLogs.build(reason) ?: return "not built (available=${TelemetryLogs.available()})"
                "built id=${built.id} file=${built.file.absolutePath} size=${built.size}"
            }
            "log_remote" -> {
                val change = intent.getStringExtra("change") ?: "00000000-0000-4000-8000-000000000000"
                "remote id=${TelemetryLogs.queueRemote(change)}"
            }
            "log_pending" -> pending()
            "log_drop" -> {
                val dropped = TelemetryQueue.withStore { LogBundles.clear(it) }
                dropped?.let { File(TelemetryLogs.dir(), it.file).delete() }
                "dropped ${dropped?.id}"
            }
            else -> "unknown op $op"
        }
    }

    private fun pending(): String = TelemetryQueue.withStore { store ->
        val pending = LogBundles.pending(store)
        val last = LogBundles.last(store)
        val file = pending?.let { File(TelemetryLogs.dir(), it.file) }
        "pending=${pending?.let { "id=${it.id} reason=${it.reason} t=${it.t} size=${it.size} tried=${it.triedT} pairs=${it.identities.size} file=${file?.absolutePath} exists=${file?.isFile}" }} " +
            "last=${last?.let { "id=${it.id} t=${it.t} logId=${it.logId} code=${it.code}" }} " +
            "files=${TelemetryLogs.dir().list()?.size ?: 0} now=${System.currentTimeMillis()}"
    } ?: "queue unavailable"
}

/** [TelemetryProbeLogReceiver] in the `:bg` process. */
class TelemetryProbeLogBgReceiver : TelemetryProbeLogReceiver()
