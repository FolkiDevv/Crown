package io.nekohasekai.sagernet.simple.telemetry

import android.util.Log
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.simple.repair.FixChange
import io.nekohasekai.sagernet.simple.repair.RepairPlan
import io.nekohasekai.sagernet.simple.repair.RepairStep
import io.nekohasekai.sagernet.simple.repair.RepairValues
import io.nekohasekai.sagernet.simple.repair.RepairVerdict
import io.nekohasekai.sagernet.simple.repair.SkipReason
import io.nekohasekai.sagernet.simple.repair.StepResult
import io.nekohasekai.sagernet.simple.repair.StepStatus
import org.json.JSONArray
import org.json.JSONObject

/**
 * `repair_run` (spec «События «Починки», подписок и импорта», connection-repair «Отправка отчёта и результатов
 * проверок», openapi `RepairRunEvent`): one run of «Починка» in enums and numbers. No text leaves: no `note`, no
 * exception message (only its class for `skip_reason = error`), no address; own servers by name, the others only in
 * the counters; `days_left` only when every subscription checked is own.
 */
object RepairRunEvent {

    const val TYPE = "repair_run"

    /** Own servers listed from «Доступность серверов» at most. */
    const val MAX_OWN_SERVERS = 100

    private val VALUE_KEYS = listOf(
        RepairValues.CLOCK_OFFSET_S, RepairValues.REACHED, RepairValues.ASKED, RepairValues.DAYS_LEFT, RepairValues.LATENCY_MS,
    )

    /** The class name RepairEngine puts before the message of a check that threw ("IOException: …"). */
    private val ERROR_CLASS = Regex("""^([A-Za-z_$][A-Za-z0-9_$.]{0,199}):""")

    /**
     * The type fields of a run with [results]: [verdict] of a finished run, or [stopped]. [server] tells a profile id own
     * (with its name) or foreign; [subscriptionsOwn]: every subscription «Подписка» looked at is own.
     */
    @JvmStatic
    fun fields(
        trigger: String,
        results: Map<RepairStep, StepResult>,
        verdict: RepairVerdict?,
        stopped: Boolean,
        subscriptionsOwn: Boolean,
        server: (Long) -> ServerInfo,
    ): JSONObject {
        val json = JSONObject().put("trigger", trigger)
        when {
            stopped || verdict == null -> json.put("verdict", "stopped")
            verdict is RepairVerdict.Fixed -> json.put("verdict", "fixed")
            verdict is RepairVerdict.CauseFound -> json.put("verdict", "cause_found").put("cause", verdict.cause.name.lowercase())
            verdict is RepairVerdict.Unknown -> json.put(
                "verdict",
                when {
                    !verdict.nothingFound -> "unknown"
                    verdict.notChecked -> "not_checked"
                    else -> "nothing_found"
                },
            )
        }
        val steps = JSONArray()
        for (step in RepairPlan.ORDER) {
            val result = results[step] ?: continue
            steps.put(step(step, result, subscriptionsOwn, server))
        }
        json.put("steps", steps)
        val fixes = JSONArray()
        verdict?.fixes?.forEach { fixes.put(it.second.name.lowercase()) }
        if (fixes.length() > 0) json.put("fixes", fixes)
        return json
    }

    private fun step(step: RepairStep, result: StepResult, subscriptionsOwn: Boolean, server: (Long) -> ServerInfo): JSONObject {
        val json = JSONObject().put("step", step.name).put("status", result.status.name.lowercase())
        if (result.findings.isNotEmpty()) {
            json.put("findings", JSONArray(result.findings.map { it.name.lowercase() }.sorted()))
        }
        result.skip?.let { skip ->
            json.put("skip_reason", skip.name.lowercase())
            if (skip == SkipReason.ERROR) {
                ERROR_CLASS.find(result.note.orEmpty())?.groupValues?.get(1)?.let { json.put("error_class", it) }
            }
        }
        val fix = result.fix ?: result.undoneFix
        if (fix != null) {
            json.put("fix", fix.name.lowercase())
            if (result.undoneFix != null) json.put("fix_undone", true)
            result.fixChange?.let { json.put("fix_change", fixChange(it, server)) }
        }
        // connection-repair: a fix tried and put back because it did not help.
        if (result.rolledBack.isNotEmpty()) json.put("fixes_rolled_back", JSONArray(result.rolledBack.map { it.name.lowercase() }))
        if (result.elapsedMs > 0) json.put("elapsed_ms", result.elapsedMs)
        val values = JSONObject()
        for (key in VALUE_KEYS) {
            val value = result.values[key] ?: continue
            if (key == RepairValues.DAYS_LEFT && !subscriptionsOwn) continue
            values.put(key, value)
        }
        if (values.length() > 0) json.put("values", values)
        if (step == RepairStep.SUBSCRIPTION && result.status != StepStatus.SKIPPED) {
            json.put("subscription", if (subscriptionsOwn) "own" else "foreign")
        }
        result.servers?.let { summary ->
            json.put(
                "counts",
                JSONObject().put("total", summary.total).put("answering", summary.answering)
                    .put("whitelist_total", summary.whitelistTotal).put("whitelist_answering", summary.whitelistAnswering)
                    .put("current_answers", if (summary.currentAnswers) 1 else 0)
                    .put("chosen", if (summary.chosenId > 0L) 1 else 0),
            )
            val own = JSONArray()
            for ((id, delay) in summary.delays) {
                if (own.length() >= MAX_OWN_SERVERS) break
                val info = server(id)
                if (!info.own) continue
                val row = JSONObject().put("name", info.name).put("ok", delay != null)
                if (delay != null && delay > 0) row.put("ms", delay)
                own.put(row)
            }
            if (own.length() > 0) json.put("own_servers", own)
        }
        return json
    }

    /**
     * The server a fix switched by reference; a number (MTU) as it was and is; anything else (DNS) only through
     * [TelemetryAddress]: scheme and host when unambiguous, else `{"set": true}` (a private DoH address carries its
     * token in the path or user info).
     */
    private fun fixChange(change: FixChange, server: (Long) -> ServerInfo): JSONObject {
        val json = JSONObject().put("setting", change.setting)
        if (change.setting == "server") {
            json.put("before", (change.before.toLongOrNull()?.let(server) ?: ServerInfo.FOREIGN).ref())
            json.put("after", (change.after.toLongOrNull()?.let(server) ?: ServerInfo.FOREIGN).ref())
        } else {
            json.put("before", settingValue(change.setting, change.before))
                .put("after", settingValue(change.setting, change.after))
        }
        return json
    }

    private val NUMBER = Regex("^-?\\d{1,9}$")

    private fun settingValue(setting: String, value: String): Any =
        if (setting == "MTU" && NUMBER.matches(value)) value else TelemetryAddress.json(value)

    /**
     * Queues the run (UI process, «Починка» of the simple interface). Builds it on the telemetry thread: it reads the
     * groups and profiles. Never throws.
     */
    @JvmStatic
    @JvmOverloads
    fun record(results: Map<RepairStep, StepResult>, verdict: RepairVerdict?, stopped: Boolean, trigger: String = "user") {
        if (BuildConfig.TELEMETRY_URL.isEmpty() || results.isEmpty()) return
        try {
            TelemetryQueue.executor.execute {
                try {
                    val groups = SagerDatabase.groupDao.allGroups().filter { it.isSubscription && !it.archive }
                    val own = groups.isNotEmpty() && groups.all(Telemetry::isOwnSubscription)
                    val fields = fields(trigger, results, verdict, stopped, own) { TelemetryServers.of(it) }
                    TelemetryQueue.recordNow(TelemetryQueue.event(TYPE, fields))
                } catch (e: Throwable) {
                    Log.w(TelemetryQueue.TAG, "repair_run not recorded", e)
                }
            }
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "repair_run not recorded", e)
        }
    }
}
