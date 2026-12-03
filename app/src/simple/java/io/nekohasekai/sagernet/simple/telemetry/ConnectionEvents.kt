package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject

/**
 * A server as the events name it (spec «Свои и чужие серверы в событиях», openapi `ServerRef`): a server of an own
 * subscription by its name as the subscription gave it, any other server only as `{foreign: true}`.
 */
class ServerInfo(@JvmField val own: Boolean, name: String) {

    /** The name only for an own server; never read for a foreign one. */
    @JvmField
    val name: String = if (own) name.take(MAX_NAME) else ""

    fun ref(): JSONObject = if (own) JSONObject().put("name", name) else JSONObject().put("foreign", true)

    companion object {
        const val MAX_NAME = 200

        @JvmField
        val FOREIGN = ServerInfo(false, "")
    }
}

/**
 * Why a session ended (`session_end.reason`); BaseService.stopRunner gets it with every stop. [APP]: the app stopped it
 * on its own (the running group or profile deleted, a backup restored, the service mode changed, a full restart), told
 * apart from the user's Stop by [EXTRA] in the stop broadcast.
 */
enum class SessionEndReason(val key: String) {
    USER("user"),
    APP("app"),
    REVOKED("revoked"),
    START_FAILED("start_failed"),
    NO_PROFILE("no_profile"),
    CONSENT_MISSING("consent_missing"),
    FAREWELL("farewell"),
    ;

    companion object {
        /** The stop broadcast's extra (SagerNet.stopService): [APP]'s key, or none for the user's Stop. */
        const val EXTRA = "crown_stop_reason"

        @JvmStatic
        fun ofStop(key: String?): SessionEndReason = if (key == APP.key) APP else USER
    }
}

/** The kind of a failed start (`connect_attempt.error_kind`), from the branch of BaseService.startProxy that failed. */
enum class ConnectErrorKind(val key: String) {
    INVALID_SERVER("invalid_server"),
    LOCAL_DNS("local_dns"),
    RULE_SET("rule_set"),
    GEO_DOWNLOAD("geo_download"),
    GEO_OTHER("geo_other"),
    CORE("core"),
    RESTART_FAILED("restart_failed"),
    OTHER("other"),
}

/** What caused an «Авто» rebuild (`auto_rebuild.trigger`). */
enum class AutoRebuildTrigger(val key: String) {
    EXHAUSTED("exhausted"),
    GROUP_CHANGED("group_changed"),
    FINISH_EARLY("finish_early"),
    RECHECK("recheck"),
    PIN("pin"),
}

/** The statistics of the member «Авто» left (`NodeStats`), only for an own server. */
class NodeStats(
    @JvmField val avgMs: Int,
    @JvmField val minMs: Int,
    @JvmField val maxMs: Int,
    @JvmField val failures: Int,
    @JvmField val dialFail: Int,
) {
    fun json(): JSONObject = JSONObject().put("avg_ms", avgMs).put("min_ms", minMs).put("max_ms", maxMs)
        .put("failures", failures).put("dial_fail", dialFail)
}

/**
 * The type fields of the connection events of `:bg` (spec «События подключения и «Авто»», openapi
 * `ConnectAttemptEvent`, `SessionEndEvent`, `AutoSwitchEvent`, `AutoRebuildEvent`, `RegimeChangeEvent`). Pure: the
 * envelope (`id`, `t`, `net`…) is TelemetryQueue.event's. A foreign server gives nothing but `{foreign: true}`: no
 * name, no error text, no measurements.
 */
object ConnectionEvents {

    const val CONNECT_ATTEMPT = "connect_attempt"
    const val SESSION_END = "session_end"
    const val AUTO_SWITCH = "auto_switch"
    const val AUTO_REBUILD = "auto_rebuild"
    const val REGIME_CHANGE = "regime_change"

    /** `first_ok_ms` is null when no check succeeded this long after Connected. */
    const val FIRST_OK_WINDOW_MS = 60_000L
    const val MAX_SWITCH_REASON = 100
    const val MAX_REGIME = 32

    /**
     * One user (or autostart, or restore) start: [connectMs] and [firstOkMs] only when it connected; a failed one by
     * its [error] kind only (the error text carries hosts, addresses and ports, so it is never sent).
     */
    @JvmStatic
    fun connectAttempt(
        connected: Boolean,
        connectMs: Long?,
        firstOkMs: Long?,
        error: ConnectErrorKind?,
        auto: Boolean,
        server: ServerInfo,
        restore: Boolean,
    ): JSONObject {
        val json = JSONObject()
            .put("outcome", if (connected) "connected" else "failed")
            .put("mode", if (auto) "auto" else "manual")
            .put("server", server.ref())
            .put("restore", restore)
        if (connected) {
            if (connectMs != null) json.put("connect_ms", connectMs.coerceAtLeast(0))
            json.put("first_ok_ms", firstOkMs?.coerceAtLeast(0) ?: JSONObject.NULL)
        } else {
            json.put("error_kind", (error ?: ConnectErrorKind.OTHER).key)
        }
        return json
    }

    /**
     * The probes an «Авто» member made between two polls, as (successes, failures): [delta] new probes (the core's
     * counter; negative after a rebuilt core), whether its last success ([okMoved]) and last failure ([failMoved]) times
     * moved, and its successes in a row since the last failure ([streak]). The core's `failures` counts a sliding
     * window, not probes, so it cannot tell. With both times moved, the streak is the successes after the last failure
     * and the rest count as failures.
     */
    @JvmStatic
    fun newProbes(delta: Int, okMoved: Boolean, failMoved: Boolean, streak: Int): Pair<Int, Int> {
        if (delta <= 0) return 0 to 0
        return when {
            okMoved && failMoved -> streak.coerceIn(0, delta - 1).let { it to delta - it }
            okMoved -> delta to 0
            failMoved -> 0 to delta
            else -> 0 to 0
        }
    }

    @JvmStatic
    fun sessionEnd(durationS: Long, reason: SessionEndReason, restarts: Int?): JSONObject {
        val json = JSONObject().put("duration_s", durationS.coerceAtLeast(0)).put("reason", reason.key)
        if (restarts != null) json.put("restarts", restarts)
        return json
    }

    /**
     * The core's selector moved from [from] to [to]. The core's [reason] and the left member's [fromStats] go only when
     * both members are own servers: the reason may name the failure of either one.
     */
    @JvmStatic
    fun autoSwitch(from: ServerInfo, to: ServerInfo, reason: String?, fromStats: NodeStats?): JSONObject {
        val json = JSONObject().put("from", from.ref()).put("to", to.ref())
        if (from.own && to.own) {
            val text = reason?.trim().orEmpty()
            if (text.isNotEmpty()) json.put("reason", text.take(MAX_SWITCH_REASON))
        }
        if (from.own && fromStats != null) json.put("from_stats", fromStats.json())
        return json
    }

    /** [counts] (probed, alive, qualified) and [hasNetwork] only for [AutoRebuildTrigger.EXHAUSTED]. */
    @JvmStatic
    fun autoRebuild(trigger: AutoRebuildTrigger, counts: Triple<Int, Int, Int>? = null, hasNetwork: Boolean? = null): JSONObject {
        val json = JSONObject().put("trigger", trigger.key)
        if (trigger == AutoRebuildTrigger.EXHAUSTED) {
            if (counts != null) {
                json.put("members_probed", counts.first).put("alive", counts.second).put("qualified", counts.third)
            }
            if (hasNetwork != null) json.put("has_network", hasNetwork)
        }
        return json
    }

    @JvmStatic
    fun regimeChange(from: String, to: String): JSONObject =
        JSONObject().put("from", from.take(MAX_REGIME)).put("to", to.take(MAX_REGIME))

    /** `first_ok_ms` of a connection made at [connectedAt]: the first success within the window, else null. */
    @JvmStatic
    fun firstOk(connectedAt: Long, okAt: Long?): Long? =
        okAt?.let { it - connectedAt }?.takeIf { it in 0..FIRST_OK_WINDOW_MS }
}

/** Links inside telemetry texts: a path, a query or user info can hold a token (a private DoH id, a subscription secret). */
object TelemetryLinks {

    private val LINK = Regex("""([A-Za-z][A-Za-z0-9+.-]*)://([^\s/?#]*)\S*""")

    /** Every link in [text] cut to its scheme and host (with the port): no user info, path, query or fragment. */
    @JvmStatic
    fun hostOnly(text: String): String =
        LINK.replace(text) { "${it.groupValues[1]}://${it.groupValues[2].substringAfterLast('@')}" }
}
