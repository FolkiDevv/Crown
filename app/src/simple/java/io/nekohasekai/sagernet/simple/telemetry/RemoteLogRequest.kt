package io.nekohasekai.sagernet.simple.telemetry

import android.util.Log

/**
 * The seam of the remote action «прислать журнал» (spec `remote-changes`, design D9) to the Пакет журнала (C8).
 *
 * [request] builds the log bundle with reason `remote` and the change's id in `meta.json` (`remote_change_id`), makes it
 * the one pending bundle and returns its `Crown-Log-Id` (UUID) at once ([TelemetryLogs.queueRemote]). C7 calls it in the
 * process that applies the change (`:bg`, inside the `/v1/sync` step of an attempt), off the main thread, and puts the
 * id into `remote_change_result.log_id`; the action's result is `done`. Step 4 of the same attempt uploads the bundle
 * (or a later attempt, when this one stops before step 4).
 *
 * Null when no bundle can be made (no own subscription or pair the backend accepts, the cleaning or the storage
 * failed): the action is recorded as not done, result `unavailable`, `skipped` `send_log:unavailable`, status
 * `partially_skipped` (the result vocabulary of openapi `RemoteChangeResultEvent`).
 */
object RemoteLogRequest {

    /** The `Crown-Log-Id` of the bundle made for change [changeId], or null when none could be made. Never throws. */
    @JvmStatic
    fun request(changeId: String): String? {
        val logId = request(changeId, TelemetryLogs::queueRemote)
        if (logId != null) {
            Log.i(TelemetryQueue.TAG, "remote change $changeId: send_log, log bundle $logId pending")
        } else {
            Log.w(TelemetryQueue.TAG, "remote change $changeId: send_log unavailable (no log bundle made)")
        }
        return logId
    }

    /** [request] over [queue] (the JVM tests give their own). */
    internal fun request(changeId: String, queue: (String) -> String?): String? =
        try {
            queue(changeId)
        } catch (e: Throwable) {
            null
        }
}
