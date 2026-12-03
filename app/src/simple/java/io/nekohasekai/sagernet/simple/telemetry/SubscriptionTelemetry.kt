package io.nekohasekai.sagernet.simple.telemetry

import android.os.SystemClock
import android.util.Log
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.`import`.ImportReport
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** The outcome of an own subscription's update (`subscription_update.outcome`). */
enum class SubscriptionOutcome(val key: String) {
    OK("ok"),
    FETCH_FAILED("fetch_failed"),
    DEVICE_LIMIT("device_limit"),
    EMPTY("empty"),
    FILTERED_ALL("filtered_all"),
    DB_ERROR("db_error"),
}

/**
 * `subscription_update` (spec «События «Починки», подписок и импорта», openapi `SubscriptionUpdateEvent`): the type
 * fields, pure. The subscription by its hash only; an error by its kind and parse issues by kind and count only: the
 * texts carry hosts, addresses, ports, values and server names, so none is sent.
 */
object SubscriptionUpdateEvent {

    const val TYPE = "subscription_update"
    const val MAX_GROUPS = 50

    /** One parse issue group as ImportReport collapses them: its kind (severity and field) and how many items. */
    class Group(val severity: String, val field: String, val count: Int)

    @JvmStatic
    fun fields(
        sub: String,
        trigger: String,
        outcome: SubscriptionOutcome,
        durationMs: Long,
        received: Int?,
        admitted: Int?,
        errorKind: String?,
        groups: List<Group>,
    ): JSONObject {
        val json = JSONObject().put("sub", sub).put("trigger", trigger).put("outcome", outcome.key)
            .put("duration_ms", durationMs.coerceAtLeast(0))
        if (received != null) json.put("received", received)
        if (admitted != null) json.put("admitted", admitted)
        if (errorKind != null) json.put("error_kind", errorKind)
        if (groups.isNotEmpty()) {
            val array = JSONArray()
            for (group in groups.take(MAX_GROUPS)) {
                array.put(
                    JSONObject().put("severity", group.severity.take(16)).put("field", group.field.take(64))
                        .put("count", group.count)
                )
            }
            json.put("parse_groups", array)
        }
        return json
    }

    /**
     * The kind of a fetch [error] (`http_NNN`, `timeout`, `dns`, `tls`, `too_large`, `web_page`, `other`). [httpMarker]
     * is the text of `subs_http_error` between the URL and the server's status; [tooLarge] the start of
     * `subs_response_too_large`; [webPage]: the answer was a web page.
     */
    @JvmStatic
    fun errorKind(error: String?, httpMarker: String, tooLarge: String, webPage: Boolean): String {
        if (webPage) return "web_page"
        val text = error.orEmpty()
        if (httpMarker.isNotEmpty() && httpMarker in text) {
            val code = text.substringAfterLast(httpMarker).trim().takeWhile { it.isDigit() }
            if (code.length == 3) return "http_$code"
        }
        if (tooLarge.isNotEmpty() && text.startsWith(tooLarge)) return "too_large"
        return when (ServerLatency.errorKind(text)) {
            "timeout" -> "timeout"
            "dns" -> "dns"
            "tls" -> "tls"
            else -> "other"
        }
    }

    /** The trigger of an update from how the refresh was asked for. */
    @JvmStatic
    fun trigger(surface: String, foreground: Boolean, repair: Boolean): String = when {
        repair -> "repair"
        surface == "Report" -> "first"
        surface == "Diff" || foreground -> "manual"
        else -> "auto"
    }
}

/**
 * The `:bg` side of `subscription_update` (touch point 27 in SubscriptionRefresh): one record per refresh of a group,
 * filled as the refresh goes, queued at its end only when the group is an own subscription (an own subscription
 * without a shortUuid has no `sub` and records nothing). Never throws, never blocks the refresh on the queue.
 */
object SubscriptionTelemetry {

    /** Set by «Починка» (UI) while its subscription update runs: the updates of `:bg` meanwhile are its. */
    const val KEY_REPAIR_REFRESH = "simple_telemetry_repair_refresh"

    /** A mark older than this is left from a «Починка» that did not clear it. */
    private const val REPAIR_MARK_MS = 5 * 60_000L

    private class Run(val trigger: String, val startedAt: Long) {
        var outcome: SubscriptionOutcome? = null
        var received: Int? = null
        var admitted: Int? = null
        var errorKind: String? = null
        var groups: List<SubscriptionUpdateEvent.Group> = emptyList()
    }

    private val runs = ConcurrentHashMap<Long, Run>()

    /** Groups whose next refresh in this process was asked by an Удалённое изменение (C7): trigger `remote`. */
    private val remote: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** C7: the next refresh of [gid] in this process is the remote change's «обновить подписку». */
    @JvmStatic
    fun markRemote(gid: Long) = guarded { remote.add(gid) }

    private val active: Boolean get() = BuildConfig.TELEMETRY_URL.isNotEmpty()

    private inline fun guarded(block: () -> Unit) {
        if (!active) return
        try {
            block()
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "subscription telemetry failed", e)
        }
    }

    /** SubscriptionRefresh.refresh starts for [gid]; [surface] is the name of its Surface. */
    @JvmStatic
    fun begin(gid: Long, surface: String, foreground: Boolean) = guarded {
        val mark = DataStore.configurationStore.getLong(KEY_REPAIR_REFRESH) ?: 0L
        val now = SystemClock.elapsedRealtime()
        val repair = mark in 1..now && now - mark < REPAIR_MARK_MS
        val trigger = if (remote.remove(gid)) "remote" else SubscriptionUpdateEvent.trigger(surface, foreground, repair)
        runs[gid] = Run(trigger, now)
    }

    /** «Починка» (UI): its update of the subscriptions starts ([on]) or is over. */
    @JvmStatic
    fun markRepair(on: Boolean) = guarded {
        if (on) DataStore.configurationStore.putLong(KEY_REPAIR_REFRESH, SystemClock.elapsedRealtime())
        else DataStore.configurationStore.remove(KEY_REPAIR_REFRESH)
    }

    /** The download failed ([deviceLimit]: refused for the panel's device limit). */
    @JvmStatic
    fun fetchFailed(gid: Long, error: String?, deviceLimit: Boolean) = guarded {
        val run = runs[gid] ?: return@guarded
        if (deviceLimit) {
            run.outcome = SubscriptionOutcome.DEVICE_LIMIT
        } else {
            run.outcome = SubscriptionOutcome.FETCH_FAILED
            run.errorKind = kindOf(error, false)
        }
    }

    /** The answer had servers ([received]) but the panel refused for its device limit. */
    @JvmStatic
    fun deviceLimit(gid: Long, received: Int) = guarded {
        val run = runs[gid] ?: return@guarded
        run.outcome = SubscriptionOutcome.DEVICE_LIMIT
        run.received = received
    }

    /** The answer had no server; [webPage]: it was a web page. */
    @JvmStatic
    fun empty(gid: Long, webPage: Boolean, report: ImportReport?) = guarded {
        val run = runs[gid] ?: return@guarded
        run.outcome = SubscriptionOutcome.EMPTY
        run.received = 0
        if (webPage) run.errorKind = "web_page"
        run.groups = groupsOf(report)
    }

    /** The filters let none of [received] servers in. */
    @JvmStatic
    fun filteredAll(gid: Long, received: Int) = guarded {
        val run = runs[gid] ?: return@guarded
        run.outcome = SubscriptionOutcome.FILTERED_ALL
        run.received = received
        run.admitted = 0
    }

    /** A write of the update failed (SubscriptionRefresh.dbError). */
    @JvmStatic
    fun dbError(gid: Long) = guarded {
        runs[gid]?.outcome = SubscriptionOutcome.DB_ERROR
    }

    /** The update went through: [received] servers came, [admitted] passed the filters; [report] its parse issues. */
    @JvmStatic
    fun updated(gid: Long, received: Int, admitted: Int, report: ImportReport?) = guarded {
        val run = runs[gid] ?: return@guarded
        if (run.outcome == null) run.outcome = SubscriptionOutcome.OK
        run.received = received
        run.admitted = admitted
        run.groups = groupsOf(report)
    }

    /** SubscriptionRefresh.refresh is over: queues the record of an own subscription (on the telemetry thread). */
    @JvmStatic
    fun end(gid: Long) = guarded {
        val run = runs.remove(gid) ?: return@guarded
        val outcome = run.outcome ?: return@guarded
        val duration = SystemClock.elapsedRealtime() - run.startedAt
        TelemetryQueue.executor.execute {
            try {
                val group = SagerDatabase.groupDao.getById(gid) ?: return@execute
                if (!Telemetry.isOwnSubscription(group)) return@execute
                val short = OwnSubscriptions.shortUuid(group.url) ?: return@execute
                val fields = SubscriptionUpdateEvent.fields(
                    sub = OwnSubscriptions.subHash(short),
                    trigger = run.trigger,
                    outcome = outcome,
                    durationMs = duration,
                    received = run.received,
                    admitted = run.admitted,
                    errorKind = run.errorKind,
                    groups = run.groups,
                )
                TelemetryQueue.recordNow(TelemetryQueue.event(SubscriptionUpdateEvent.TYPE, fields))
            } catch (e: Throwable) {
                Log.w(TelemetryQueue.TAG, "subscription_update not recorded", e)
            }
        }
    }

    private fun groupsOf(report: ImportReport?): List<SubscriptionUpdateEvent.Group> =
        report?.issueGroups().orEmpty().map { SubscriptionUpdateEvent.Group(it.severity, it.field, it.count) }

    private fun kindOf(error: String?, webPage: Boolean): String {
        val marker = app.getString(R.string.subs_http_error, "\u0001", "\u0002")
        val between = marker.substringAfter('\u0001', "").substringBefore('\u0002', "")
        val tooLarge = app.getString(R.string.subs_response_too_large, 1).takeWhile { !it.isDigit() } // any script of digits
        return SubscriptionUpdateEvent.errorKind(error, between, tooLarge, webPage)
    }
}
