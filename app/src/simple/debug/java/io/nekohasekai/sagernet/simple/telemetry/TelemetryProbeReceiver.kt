package io.nekohasekai.sagernet.simple.telemetry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject

/**
 * DEBUG BUILDS ONLY (source set `src/simple/debug`, never in a release APK): drives the telemetry queue from adb before
 * real events exist (batches C3-C5). Exported but guarded by `android.permission.DUMP`, which the adb shell holds and
 * no app can get. [TelemetryProbeReceiver] runs in the UI process, [TelemetryProbeBgReceiver] in `:bg`:
 *
 * ```
 * adb shell am broadcast -n dev.folki.crown.debug/io.nekohasekai.sagernet.simple.telemetry.TelemetryProbeReceiver \
 *     --es op enqueue --ei size 1024 --ei count 100 [--el age_ms 691200000]
 * ```
 * ops: `enqueue` (synthetic `debug_probe` events of about `size` bytes, optionally `age_ms` old), `file` (`count` event
 * files, as a crashing process writes them), `move` (move the files into the queue now), `reconcile` (the flag),
 * `trim` (the age limit now), `snapshot` (C5: the settings snapshot check now, `--ez force true` forgets the last one
 * first; prints the outcome and hash, never the content), `stats` (counters only), `net` (the network context an event
 * gets now), `last` (the body of the newest queued event), `latency_rows` (measurements waiting in the hourly aggregate), `latency_close` (closes
 * every window, the current one too, into `server_latency` events now), C6: `send` (one attempt now on its own thread,
 * `:bg` only; outcome and route in logcat), `send_now` (the one-time job), `sender` (last attempts, Retry-After gate,
 * farewell, route plan), C7: `remote_state`, `remote_feed`, `remote_resume` ([RemoteProbe]). The answer is the broadcast's result data and a `CrownTelemetry` logcat line.
 */
open class TelemetryProbeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        TelemetryQueue.executor.execute {
            val answer = try {
                run(intent)
            } catch (e: Throwable) {
                "error: $e"
            }
            Log.i(TelemetryQueue.TAG, "probe[${TelemetryQueue.process}] ${intent.getStringExtra("op")}: $answer")
            pending.resultData = answer
            pending.finish()
        }
    }

    private fun run(intent: Intent): String {
        if (!Telemetry.configured) return "no telemetry in this build"
        val count = intent.getIntExtra("count", 1).coerceIn(1, 2000) // one call stays well inside the broadcast timeout
        return when (val op = intent.getStringExtra("op") ?: "stats") {
            "enqueue" -> {
                val size = intent.getIntExtra("size", 256).coerceIn(0, 1024 * 1024)
                val age = intent.getLongExtra("age_ms", 0L)
                val results = HashMap<String, Int>()
                repeat(count) {
                    val result = TelemetryQueue.recordNow(probe(size, age))?.name ?: "UNAVAILABLE"
                    results[result] = (results[result] ?: 0) + 1
                }
                "$results; ${stats()}"
            }

            "file" -> {
                val written = (1..count).count { TelemetryQueue.recordFile(probe(intent.getIntExtra("size", 256), 0L)) }
                "files written $written; ${stats()}"
            }

            "move" -> "files moved ${TelemetryQueue.moveFiles()}; ${stats()}"
            "reconcile" -> "transition ${TelemetrySwitch.reconcileNow("probe")}; ${stats()}"
            "trim" -> "aged out ${TelemetryQueue.withStore { it.trimAge(TelemetryQueue.now()) }}; ${stats()}"
            // C4: the hourly server_latency aggregate without waiting the hour out.
            "latency_rows" -> "latency rows ${TelemetryQueue.withStore { it.latency.before(Long.MAX_VALUE).size }}; ${stats()}"
            "latency_close" -> "server_latency events ${ConnectionTelemetry.closeLatency(current = true)}; ${stats()}"
            // C5: check the settings snapshot now (`force`: forget the last one first, so one is queued). Only the hash is
            // printed; the content is read from the queue dump.
            "snapshot" -> {
                if (intent.getBooleanExtra("force", false)) TelemetryQueue.withStore { SnapshotQueue.forget(it) }
                val outcome = TelemetrySnapshot.checkNow("probe")
                val hash = TelemetryQueue.withStore { it.get(SnapshotQueue.KEY_HASH) }
                "snapshot $outcome hash=$hash; ${stats()}"
            }
            "stats" -> stats()
            // The network context an event recorded now gets (read here, on the receiver's thread).
            "net" -> "net ${TelemetryNet.read().json()}; underlying=${io.nekohasekai.sagernet.SagerNet.underlyingNetwork}"
            // The newest queued event as it will be sent (its envelope, `net` included).
            "last" -> "last ${TelemetryQueue.withStore { it.oldest(TelemetryStore.MAX_EVENTS).lastOrNull()?.body }}"
            // C6: one attempt now, in this process (only :bg sends). It may take a minute (timeouts), longer than a
            // broadcast may wait: it runs on its own thread, the outcome and the route go to logcat (`attempt (probe)`),
            // never bodies or pairs.
            "send" -> {
                Thread({ TelemetrySender.attempt("probe") }, "crown-telemetry-probe").start()
                "attempt started; see the `attempt (probe)` line"
            }
            // C6: the one-time WorkManager job ("send now", KEEP), as the UI triggers do.
            "send_now" -> {
                TelemetryWork.sendNow("probe")
                "send now enqueued"
            }
            // C6: the stored state of the last attempts, the Retry-After gate, the farewell and the route plan now.
            "sender" -> TelemetryQueue.withStore { store ->
                val status = SenderState.status(store)
                "sender lastAttempt=${status.lastAttemptT} outcome=${status.lastOutcome?.key} lastDelivery=${status.lastDeliveryT} " +
                    "waiting=${status.waiting} notBefore=${store.get(SenderState.KEY_NOT_BEFORE)} now=${System.currentTimeMillis()} " +
                    "farewell=${status.farewell} farewellSince=${store.get(SenderState.KEY_FAREWELL_SINCE)} " +
                    "farewellQueued=${store.get(SenderState.KEY_FAREWELL_ID)?.let { store.contains(it) }} " +
                    "plan=${TelemetryHttp.plan().joinToString(",") { it.key }}; ${stats()}"
            } ?: "queue unavailable"
            // C7: RemoteProbe (remote_state, remote_feed, remote_resume).
            "remote_state" -> RemoteProbe.state()
            "remote_feed" -> RemoteProbe.feed(intent)
            "remote_resume" -> RemoteProbe.resume()
            else -> "unknown op $op"
        }
    }

    private fun probe(size: Int, ageMs: Long): TelemetryEvent {
        val base = TelemetryQueue.event("debug_probe")
        val event = TelemetryEvent(
            base.id, base.type, base.process, base.t - ageMs, base.mono - ageMs, base.boot, base.vc, JSONObject(), base.net,
        )
        val pad = (size - event.queued().size - 10).coerceAtLeast(0)
        if (pad == 0) return event
        return TelemetryEvent(
            event.id, event.type, event.process, event.t, event.mono, event.boot, event.vc,
            JSONObject().put("pad", "x".repeat(pad)), event.net,
        )
    }

    private fun stats(): String = TelemetryQueue.withStore { store ->
        val (rows, bytes) = store.size()
        val dropped = store.dropped()
        val pairs = store.pairs()?.let { org.json.JSONArray(it).length() } ?: 0
        val first = store.oldest(1).firstOrNull()?.seq
        "process=${TelemetryQueue.process} pid=${android.os.Process.myPid()} name=${io.nekohasekai.sagernet.SagerNet.application.process} enabled=${store.enabled()} pairs=$pairs rows=$rows bytes=$bytes " +
            "firstSeq=$first dropped(age=${dropped.age} overflow=${dropped.overflow} rejected=${dropped.rejected}) " +
            "files=${TelemetryQueue.files().count()}"
    } ?: "pid=${android.os.Process.myPid()} queue unavailable; files=${TelemetryQueue.files().count()}"
}

/** [TelemetryProbeReceiver] in the `:bg` process. */
class TelemetryProbeBgReceiver : TelemetryProbeReceiver()
