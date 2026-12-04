package io.nekohasekai.sagernet.simple.telemetry

import android.os.SystemClock
import android.util.Log
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorCore
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorProfiles
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.simple.SimpleHooks
import org.json.JSONObject
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/**
 * The connection events of `:bg` (design D3, spec «События подключения и «Авто»», «Часовой агрегат задержек своих
 * серверов»), fed by BaseService, SimpleHooks, AutoSelectorRuntime and the test sessions (touch point 27). Both
 * interfaces start and stop the same service, so each event comes once whichever interface did it.
 *
 * Every hook only hands its values to one telemetry thread and returns: nothing here waits on a database, delays a
 * start or a stop, or throws into the service. The session lives in this process's memory (a `:bg` that dies takes
 * its session with it: `service_restore` and `process_death` tell that story), except what [SimpleHooks] already keeps
 * in the settings.
 */
object ConnectionTelemetry {

    private const val TAG = TelemetryQueue.TAG

    /** A build without a backend address does nothing at all, not even a thread. */
    private val active: Boolean get() = BuildConfig.TELEMETRY_URL.isNotEmpty()

    private val thread: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor(ThreadFactory { r -> Thread(r, "crown-telemetry-conn").apply { isDaemon = true } })
    }

    /** Runs [block] on the telemetry thread; whatever it throws stays there. */
    private fun post(block: () -> Unit) {
        if (!active) return
        try {
            thread.execute {
                try {
                    block()
                } catch (e: Throwable) {
                    Log.w(TAG, "connection telemetry failed", e)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "connection telemetry not started", e)
        }
    }

    // State below: the telemetry thread only.

    /** A start not connected yet: the user's, an autostart's or a restore's, never an in-place restart's. */
    private class Attempt(val profileId: Long, val startedAt: Long, val restore: Boolean)

    /** A connection from its first Connected until a stop that is not an in-place restart. */
    private class Session(val attempt: Attempt, val connectedAt: Long) {
        val eventId = TelemetryEvent.newId()
        var restarts = 0
        var reported = false
        var timeout: ScheduledFuture<*>? = null
    }

    private var attempt: Attempt? = null
    private var session: Session? = null
    private var stopReason = SessionEndReason.USER

    // ------------------------------------------------------------------------------------------------ BaseService

    /** BaseService.startProxy with a profile to start. A start within a running session (a restart) is no attempt. */
    @JvmStatic
    fun onStarting(profileId: Long, restore: Boolean) {
        val now = SystemClock.elapsedRealtime()
        post {
            flushPending()
            if (session != null) return@post
            attempt = Attempt(profileId, now, restore)
        }
    }

    /** SimpleHooks.onServiceStarted: Connected. The attempt is recorded once a check succeeds or the window is over. */
    @JvmStatic
    fun onConnected() {
        val now = SystemClock.elapsedRealtime()
        post {
            if (session != null) return@post
            val started = attempt ?: return@post
            attempt = null
            val opened = Session(started, now)
            session = opened
            flushPending()
            savePending(opened)
            opened.timeout = thread.schedule({
                try {
                    reportConnected(opened, null)
                } catch (e: Throwable) {
                    Log.w(TAG, "connection telemetry failed", e)
                }
            }, ConnectionEvents.FIRST_OK_WINDOW_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** A check of the running connection succeeded (a URL test of it, or «Авто» found its member working). */
    @JvmStatic
    fun onCheckOk() {
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        post {
            val open = session ?: return@post
            if (!open.reported) reportConnected(open, now)
        }
    }

    /**
     * BaseService.failRunner: a start failed. Only the first start of a session is an attempt; a failed restart ends its
     * session with [SessionEndReason.START_FAILED] (the stop that follows says so).
     */
    @JvmStatic
    fun onStartFailed(kind: ConnectErrorKind) {
        val now = SystemClock.elapsedRealtime()
        post {
            if (session != null) return@post
            val failed = attempt ?: return@post
            attempt = null
            val server = serverOf(failed.profileId)
            record(
                ConnectionEvents.CONNECT_ATTEMPT,
                ConnectionEvents.connectAttempt(
                    connected = false, connectMs = now - failed.startedAt, firstOkMs = null, error = kind,
                    auto = server.second, server = server.first, restore = failed.restore,
                ),
            )
        }
    }

    /** BaseService.stopRunner of any stop but an in-place restart: why it stops (the last such call wins). */
    @JvmStatic
    fun onStopRequested(reason: SessionEndReason) = post { stopReason = reason }

    /**
     * SimpleHooks.onServiceStopped: [restart] keeps the session (one more internal restart), anything else ends it. A
     * session this process did not see (a `:bg` that died; its stored start is stale) has no `session_end`.
     */
    @JvmStatic
    fun onStopped(restart: Boolean) {
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        post {
            val open = session
            if (restart) {
                if (open != null) open.restarts++
                return@post
            }
            val reason = stopReason
            stopReason = SessionEndReason.USER
            attempt = null
            session = null
            if (open != null) {
                open.timeout?.cancel(false)
                if (!open.reported) reportConnected(open, null)
                record(ConnectionEvents.SESSION_END, ConnectionEvents.sessionEnd((now - open.connectedAt) / 1000, reason, open.restarts))
            }
        }
    }

    private fun connected(open: Session, okAt: Long?): JSONObject {
        val server = serverOf(open.attempt.profileId)
        return ConnectionEvents.connectAttempt(
            connected = true,
            connectMs = open.connectedAt - open.attempt.startedAt,
            firstOkMs = ConnectionEvents.firstOk(open.connectedAt, okAt),
            error = null, auto = server.second, server = server.first, restore = open.attempt.restore,
        )
    }

    /** The event id of [open]'s connect_attempt: the one saved as pending, so a copy queued after a death is the same. */
    private fun reportConnected(open: Session, okAt: Long?) {
        if (open.reported) return
        open.reported = true
        open.timeout?.cancel(false)
        val fields = connected(open, okAt)
        TelemetryQueue.recordNow(TelemetryQueue.event(ConnectionEvents.CONNECT_ATTEMPT, fields, open.eventId))
        TelemetryQueue.withStore { it.put(KEY_PENDING, null) }
    }

    /**
     * The state key of a connect_attempt waiting for its first good check (up to a minute): if this `:bg` dies first,
     * the next one queues it as saved (server as known at Connected, `first_ok_ms` null). The same event id either
     * way: the queue keeps one of the two.
     */
    private const val KEY_PENDING = "conn_pending_attempt"

    private var pendingChecked = false

    private fun savePending(open: Session) {
        val event = TelemetryQueue.event(ConnectionEvents.CONNECT_ATTEMPT, connected(open, null), open.eventId).queued()
        val saved = JSONObject().put("id", event.id).put("vc", event.vc).put("t", event.t).put("mono", event.mono)
            .put("boot", event.boot).put("body", event.body).toString()
        // Nothing is kept while telemetry is off: a later own subscription must not bring it back.
        TelemetryQueue.withStore { it.put(KEY_PENDING, if (it.enabled()) saved else null) }
    }

    /** Once per process (once the store answered), before its own attempt: queues the one a dead `:bg` left pending. */
    private fun flushPending() {
        if (pendingChecked) return
        pendingChecked = TelemetryQueue.withStore { store ->
            val saved = store.get(KEY_PENDING)
            if (saved != null) {
                store.put(KEY_PENDING, null)
                val j = JSONObject(saved)
                // The insert itself does nothing while telemetry is off.
                store.insert(
                    QueuedEvent(j.getString("id"), j.getLong("vc"), j.getLong("t"), j.getLong("mono"), j.getInt("boot"), j.getString("body")),
                    TelemetryQueue.now(),
                )
            }
            true
        } == true
    }

    /**
     * The server a connection of [profileId] runs and whether it is «Авто»: for an auto-selector the member it runs now
     * (foreign while it has none), for anything else the profile itself.
     */
    private fun serverOf(profileId: Long): Pair<ServerInfo, Boolean> {
        val profile = SagerDatabase.proxyDao.getById(profileId) ?: return ServerInfo.FOREIGN to false
        if (profile.type != AutoSelectorProfiles.TYPE) return TelemetryServers.of(profile) to false
        val member = autoMember
        return (if (member > 0L) TelemetryServers.of(member) else ServerInfo.FOREIGN) to true
    }

    // ------------------------------------------------------------------------------------------------ «Авто»

    /** The member the running selector uses, by profile id; -1 none (AutoSelectorRuntime's polls). */
    @Volatile
    private var autoMember = -1L

    /** [ids] is the build's own map: a rebuild of the same selector has a new one, and its tags are new members. */
    private class AutoPoll(
        val selectorId: Long,
        val ids: Map<String, Long>,
        val selectedTag: String,
        val members: Map<String, AutoSelectorStatus.Member>,
    )

    private var lastPoll: AutoPoll? = null

    /**
     * AutoSelectorRuntime.onSample of the running build [selectorId] (members by tag -> profile id [ids]): the member it
     * uses, a switch since the last poll, the probes of own members since then for the aggregate, and a working member
     * as the first good check.
     */
    @JvmStatic
    fun onAutoSample(selectorId: Long, ids: Map<String, Long>, sample: AutoSelectorCore.Sample) {
        if (!active) return
        val selected = ids[sample.selectedTag] ?: -1L
        autoMember = selected
        post {
            val previous = lastPoll?.takeIf { it.selectorId == selectorId && it.ids === ids }
            val members = sample.members.associateBy { it.tag }
            lastPoll = AutoPoll(selectorId, ids, sample.selectedTag, members)
            if (sample.members.any { it.selected && it.isUsable }) {
                val open = session
                if (open != null && !open.reported) reportConnected(open, SystemClock.elapsedRealtime())
            }
            if (previous == null) return@post
            // One event per switch of the TCP member (the UDP one follows on its own); a switch to a member that does not
            // work either (every member dead: the core goes on switching between them) is none.
            if (previous.selectedTag.isNotEmpty() && sample.selectedTag.isNotEmpty() &&
                previous.selectedTag != sample.selectedTag && members[sample.selectedTag]?.isUsable == true
            ) {
                val from = ids[previous.selectedTag]?.let(TelemetryServers::of) ?: ServerInfo.FOREIGN
                val to = ids[sample.selectedTag]?.let(TelemetryServers::of) ?: ServerInfo.FOREIGN
                val left = members[previous.selectedTag] ?: previous.members[previous.selectedTag]
                val stats = left?.let { NodeStats(it.averageMs, it.minMs, it.maxMs, it.failures, it.dialFail) }
                record(ConnectionEvents.AUTO_SWITCH, ConnectionEvents.autoSwitch(from, to, sample.lastSwitchReason, stats))
            }
            // The core's probes since the last poll: successes at the member's average, failures by their error.
            val rows = ArrayList<LatencyRow>()
            val window = ServerLatency.windowStart(System.currentTimeMillis())
            for ((tag, member) in members) {
                val before = previous.members[tag] ?: continue
                val (successes, failures) = ConnectionEvents.newProbes(
                    member.probes - before.probes,
                    okMoved = member.lastOkMs > before.lastOkMs,
                    failMoved = member.lastFailureMs > before.lastFailureMs,
                    streak = member.streak,
                )
                if (failures == 0 && successes == 0) continue
                val server = ids[tag]?.let(TelemetryServers::of)?.takeIf { it.own } ?: continue
                repeat(successes.coerceAtMost(MAX_ROWS_PER_POLL)) {
                    rows += LatencyRow(window, server.name, LatencySource.AUTO_CORE.key, member.averageMs.coerceAtLeast(0), "")
                }
                val kind = ServerLatency.errorKind(member.lastError)
                repeat(failures.coerceAtMost(MAX_ROWS_PER_POLL)) {
                    rows += LatencyRow(window, server.name, LatencySource.AUTO_CORE.key, -1, kind)
                }
            }
            addLatency(rows)
        }
    }

    /** One member cannot have probed more often than this between two polls (2–10 s apart); more is a counter jump. */
    private const val MAX_ROWS_PER_POLL = 20

    /** The running selector is gone (ProxyInstance closed): no member, and the next build starts new counters. */
    @JvmStatic
    fun onAutoClosed() {
        if (!active) return
        autoMember = -1L
        post { lastPoll = null }
    }

    /** AutoSelectorRuntime: a rebuild of the running «Авто» was decided (or, for an exhausted pool, considered). */
    @JvmStatic
    @JvmOverloads
    fun onAutoRebuild(trigger: AutoRebuildTrigger, counts: Triple<Int, Int, Int>? = null, hasNetwork: Boolean? = null) =
        post { record(ConnectionEvents.AUTO_REBUILD, ConnectionEvents.autoRebuild(trigger, counts, hasNetwork)) }

    // ------------------------------------------------------------------------------------------------ regime

    /** NetworkRegimeWatcher: a check changed the regime the traffic mode follows. */
    @JvmStatic
    fun onRegimeChanged(from: String, to: String) {
        if (from == to) return
        post { record(ConnectionEvents.REGIME_CHANGE, ConnectionEvents.regimeChange(from, to)) }
    }

    // ------------------------------------------------------------------------------------------------ latency

    /**
     * URL test results of profiles ([profileId] to the delay in ms, or null with an [error]) from [source]; only own
     * servers count. Results of a test of the running connection also count as its first good check.
     */
    @JvmStatic
    fun onLatency(source: LatencySource, profileId: Long, ms: Int?, error: String?) {
        if (!active) return
        if (source == LatencySource.CURRENT_CONNECTION && ms != null && ms >= 0) onCheckOk()
        val t = System.currentTimeMillis()
        post {
            val id = if (profileId > 0L) profileId else return@post
            // A test of the running «Авто» connection measures the member it runs now; no other test of one counts.
            val profile = SagerDatabase.proxyDao.getById(id) ?: return@post
            val server = if (profile.type == AutoSelectorProfiles.TYPE) {
                if (source != LatencySource.CURRENT_CONNECTION) return@post
                autoMember.takeIf { it > 0L }?.let(TelemetryServers::of) ?: return@post
            } else {
                TelemetryServers.of(profile)
            }
            if (!server.own) return@post
            val ok = ms != null && ms >= 0
            addLatency(
                listOf(
                    LatencyRow(
                        ServerLatency.windowStart(t), server.name, source.key, if (ok) ms!! else -1,
                        if (ok) "" else ServerLatency.errorKind(error),
                    )
                )
            )
        }
    }

    private fun addLatency(rows: List<LatencyRow>) {
        if (rows.isEmpty()) return
        TelemetryQueue.withStore { store ->
            if (!store.enabled()) return@withStore
            store.transaction {
                closeLatency(store, false)
                store.latency.add(rows)
            }
        }
    }

    /**
     * Closes the windows that are over ([current]: the running one too, the debug probe's way to check an hour without
     * waiting it out) into `server_latency` events. Called on every measurement, at Connected and at a stop; C6 may
     * call it before a send. Blocking: off the main thread.
     */
    @JvmStatic
    fun closeLatency(current: Boolean): Int = TelemetryQueue.withStore { closeLatency(it, current) } ?: 0

    private fun closeLatency(store: TelemetryStore, current: Boolean): Int {
        val now = System.currentTimeMillis()
        val before = if (current) Long.MAX_VALUE else ServerLatency.windowStart(now)
        return store.latency.close(before) { fields ->
            store.insert(TelemetryQueue.event(ServerLatency.TYPE, fields).queued(), TelemetryQueue.now())
        }
    }

    /** Closes the windows that are over, on the telemetry thread (service start and stop). */
    @JvmStatic
    fun closeDueLater() = post { closeLatency(false) }

    // ------------------------------------------------------------------------------------------------ queue

    private fun record(type: String, fields: JSONObject) {
        TelemetryQueue.recordNow(TelemetryQueue.event(type, fields))
    }
}

/** Own or foreign, from the stored profile and its group (C1's own-subscription check). */
object TelemetryServers {

    /** The profile with [profileId]; foreign when it is gone or the database fails. Blocking. */
    @JvmStatic
    fun of(profileId: Long): ServerInfo = try {
        SagerDatabase.proxyDao.getById(profileId)?.let(::of) ?: ServerInfo.FOREIGN
    } catch (e: Throwable) {
        ServerInfo.FOREIGN
    }

    /** [profile] is own when its group is an own subscription; its name is the subscription's, never its address. */
    @JvmStatic
    fun of(profile: ProxyEntity): ServerInfo = try {
        val group = SagerDatabase.groupDao.getById(profile.groupId)
        if (group != null && Telemetry.isOwnSubscription(group)) ServerInfo(true, profile.outbound.name) else ServerInfo.FOREIGN
    } catch (e: Throwable) {
        ServerInfo.FOREIGN
    }
}
