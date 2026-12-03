package io.nekohasekai.sagernet.simple.telemetry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * DEBUG BUILDS ONLY (source set `src/simple/debug`, never in a release APK; guarded by `android.permission.DUMP` like
 * [TelemetryProbeReceiver]): drives the stability events (C3) from adb. [TelemetryProbeStabilityReceiver] runs in the UI
 * process, [TelemetryProbeStabilityBgReceiver] in `:bg`:
 *
 * ```
 * adb shell am broadcast -n dev.folki.crown.debug/io.nekohasekai.sagernet.simple.telemetry.TelemetryProbeStabilityBgReceiver \
 *     --es op go_panic
 * ```
 * ops:
 * - `go_panic`: a Go `panic` inside the core library without changing the core: a gomobile proxy with a refnum Go never
 *   handed out makes the Go side panic `seq.Inc: unknown refnum: -2000000000` (golang/mobile bind/seq/ref.go). Only in `:bg`, where
 *   the core is loaded. The process dies, the broadcast gets no answer.
 * - `java_crash`: an uncaught exception on the main thread whose message holds a URL (it must not reach the event).
 * - `exits`: read the exit records now (normally 10 s after the start), answer the number of events made.
 * - `dump`: the newest queued events, one line each: seq, type, kind/outcome, id.
 */
open class TelemetryProbeStabilityReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (val op = intent.getStringExtra("op")) {
            "go_panic" -> {
                Log.i(TelemetryQueue.TAG, "probe[${TelemetryQueue.process}] go_panic")
                goPanic()
            }

            "java_crash" -> Handler(Looper.getMainLooper()).post {
                throw IllegalStateException("crown probe crash, see https://example.invalid/secret-path?token=abc")
            }

            else -> {
                val pending = goAsync()
                TelemetryQueue.executor.execute {
                    val answer = try {
                        when (op) {
                            "exits" -> "events made ${TelemetryStability.readExits()}"
                            "dump" -> dump(intent.getIntExtra("count", 10).coerceIn(1, 100))
                            else -> "unknown op $op"
                        }
                    } catch (e: Throwable) {
                        "error: $e"
                    }
                    Log.i(TelemetryQueue.TAG, "probe[${TelemetryQueue.process}] $op: $answer")
                    pending.resultData = answer
                    pending.finish()
                }
            }
        }
    }

    private fun goPanic() {
        if (TelemetryQueue.process != "bg") {
            Log.w(TelemetryQueue.TAG, "go_panic: only in :bg")
            return
        }
        val type = Class.forName("io.throneproj.mobile.StringBox")
        val constructor = type.getDeclaredConstructor(Int::class.javaPrimitiveType)
        constructor.isAccessible = true
        val box = constructor.newInstance(-2_000_000_000)
        type.getMethod("getValue").invoke(box) // Go: seq.Inc -> panic("seq.Inc: unknown refnum: -2000000000")
        Log.w(TelemetryQueue.TAG, "go_panic: the core did not panic")
    }

    private fun dump(count: Int): String = TelemetryQueue.withStore { store ->
        val rows = store.oldest(5000).takeLast(count)
        rows.joinToString("\n", prefix = "rows ${rows.size}\n") { row ->
            val body = JSONObject(row.body)
            val detail = body.optString("kind").ifEmpty { body.optString("outcome") }
            "${row.seq} ${body.optString("type")} $detail ${row.id} process=${body.optString("process")}"
        }
    } ?: "queue unavailable"
}

/** [TelemetryProbeStabilityReceiver] in the `:bg` process. */
class TelemetryProbeStabilityBgReceiver : TelemetryProbeStabilityReceiver()
