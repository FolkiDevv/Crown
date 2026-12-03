package io.nekohasekai.sagernet.simple.telemetry

import android.util.Log

/**
 * The seam of the remote action «прислать журнал» (spec `remote-changes`, design D9) for batch C8 (Пакет журнала).
 *
 * C8 provides: build the log package with reason `remote` and the change's id in `meta.json` (`id` of the Удалённое
 * изменение), keep it as the one pending package, and return its `Crown-Log-Id` (UUID) at once; the sender's step 4
 * uploads it. C7 calls [request] in the process that applied the change (usually `:bg`), off the main thread, and puts
 * the returned id into `remote_change_result.log_id`.
 *
 * Until C8: no package can be made, so the action is recorded as not done: result `unavailable`, `skipped`
 * `send_log:unavailable`, status `partially_skipped` (the result vocabulary of openapi `RemoteChangeResultEvent`).
 */
object RemoteLogRequest {

    /** The `Crown-Log-Id` of the package made for change [changeId], or null when none could be made. Never throws. */
    @JvmStatic
    fun request(changeId: String): String? {
        Log.i(TelemetryQueue.TAG, "remote change $changeId: send_log is not available in this build (log package: C8)")
        return null
    }
}
