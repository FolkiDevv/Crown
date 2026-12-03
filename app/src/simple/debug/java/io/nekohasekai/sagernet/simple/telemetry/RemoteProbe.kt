package io.nekohasekai.sagernet.simple.telemetry

import android.content.Intent
import android.os.Process
import android.util.Log
import io.nekohasekai.sagernet.SagerNet
import java.io.File

/**
 * DEBUG BUILDS ONLY: the remote-change ops of [TelemetryProbeReceiver] (UI) and its `:bg` subclass.
 * - `remote_state`: the stored `last_n` per HWID (HWID shortened) and the history rows (ids, `n`, state, status, lease,
 *   the keys of the settings, the action results, the dropped count and `notified`; no values).
 * - `remote_feed --es file <name>`: a signed change (`{kid, payload, sig}`) or a `/v1/sync` answer (`{changes: [...]}`)
 *   from `files/remote/<name>` of the app (write it with `run-as`), through the real check and apply path, no network.
 *   `--es die claimed|effects|action:<name>` kills this process at that step (after the claim's commit; after the
 *   settings took effect; after that action's result was stored). `--el at <wall ms>` waits until then first (up to
 *   8 s), so a feed to the UI and to `:bg` at once races for real.
 * - `remote_resume`: every pending lease runs out now and the resume runs (as the next `/v1/sync` would after 10 min).
 *   Send it only after the process that died (`die`) is gone: a live holder's row would be run twice.
 */
object RemoteProbe {

    fun state(): String {
        val store = RemoteChanges.store()
        val lastN = store.lastNRows().joinToString(",") { "${it.hwid.take(4)}…=${it.lastN}" }
        val rows = store.history().joinToString(" ") {
            val keys = it.record.optJSONArray("settings")?.let { a -> (0 until a.length()).joinToString("+") { i -> a.getJSONObject(i).optString("key") } }
            "${it.id}:n=${it.n}:${it.state}:${it.record.optString("status")}:lease=${it.leaseUntil}:settings=$keys" +
                ":effects=${it.record.optBoolean("effects")}:results=${it.record.optJSONObject("results")}" +
                ":dropped=${it.record.optJSONArray("dropped")?.length() ?: 0}:notified=${it.record.optBoolean("notified")}"
        }
        return "remote last_n=[$lastN] history(${store.history().size})=[$rows]"
    }

    fun feed(intent: Intent): String {
        val name = intent.getStringExtra("file") ?: return "remote_feed needs --es file <name>"
        val dir = File(SagerNet.application.filesDir, "remote")
        val file = File(dir, name)
        if (file.parentFile?.canonicalPath != dir.canonicalPath) return "file must be directly in files/remote"
        if (!file.isFile) return "no file files/remote/$name"
        val die = intent.getStringExtra("die")
        val at = intent.getLongExtra("at", 0L)
        val wait = at - System.currentTimeMillis()
        if (at > 0 && wait > 8_000) return "at is more than 8 s ahead"
        if (wait > 0) Thread.sleep(wait)
        if (die != null) {
            RemoteChanges.stepHook = { step ->
                if (step == die) {
                    Log.w(TelemetryQueue.TAG, "probe[${TelemetryQueue.process}] remote_feed: dying at $step")
                    Process.killProcess(Process.myPid())
                }
            }
        }
        return try {
            "remote_feed: " + RemoteChanges.feed(file.readText())
        } finally {
            RemoteChanges.stepHook = null
        }
    }

    fun resume(): String {
        RemoteChanges.resumeAllNow()
        return "remote_resume: " + state()
    }
}
