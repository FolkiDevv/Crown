package io.nekohasekai.sagernet.simple.telemetry

import android.content.Intent
import io.nekohasekai.sagernet.SagerNet
import java.io.File

/**
 * DEBUG BUILDS ONLY: the remote-change ops of [TelemetryProbeReceiver] (UI) and its `:bg` subclass.
 * - `remote_state`: the stored `last_n` per HWID (HWID shortened) and the history rows (ids, `n`, state and status only).
 * - `remote_feed --es file <name>`: a signed change (`{kid, payload, sig}`) or a `/v1/sync` answer (`{changes: [...]}`)
 *   from `files/remote/<name>` of the app (write it with `run-as`), through the real check and apply path, no network.
 */
object RemoteProbe {

    fun state(): String {
        val store = RemoteChanges.store()
        val lastN = store.lastNRows().joinToString(",") { "${it.hwid.take(4)}…=${it.lastN}" }
        val rows = store.history().joinToString(" ") {
            "${it.id}:n=${it.n}:${it.state}:${it.record.optString("status")}"
        }
        return "remote last_n=[$lastN] history(${store.history().size})=[$rows]"
    }

    fun feed(intent: Intent): String {
        val name = intent.getStringExtra("file") ?: return "remote_feed needs --es file <name>"
        val dir = File(SagerNet.application.filesDir, "remote")
        val file = File(dir, name)
        if (file.parentFile?.canonicalPath != dir.canonicalPath) return "file must be directly in files/remote"
        if (!file.isFile) return "no file files/remote/$name"
        return "remote_feed: " + RemoteChanges.feed(file.readText())
    }
}
