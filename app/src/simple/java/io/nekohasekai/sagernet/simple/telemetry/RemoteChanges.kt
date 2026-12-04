package io.nekohasekai.sagernet.simple.telemetry

import android.content.pm.PackageManager
import android.util.Log
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.group.SubscriptionQueue
import io.nekohasekai.sagernet.group.SubscriptionScheduler
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import io.nekohasekai.sagernet.simple.modes.TrafficModeApplier
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.simple.repair.RemoteRepair
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable

/** [TelemetrySql] over `sager_net.db`: Room's own write transaction, so DataStore writes inside it join it. */
class RoomSql(private val db: SagerDatabase) : TelemetrySql {
    private val support: SupportSql get() = SupportSql(db.openHelper.writableDatabase)
    override fun execute(sql: String, vararg args: Any?): Int = support.execute(sql, *args)
    override fun <T> query(sql: String, vararg args: Any?, row: (SqlRow) -> T): List<T> = support.query(sql, *args, row = row)
    override fun <T> transaction(block: () -> T): T = db.runInTransaction(Callable { block() })
}

/**
 * Удалённые изменения on the device (design D7; spec `remote-changes`). The sender's `/v1/sync` step ([TelemetrySync])
 * hands the changes here in `:bg`; a debug probe may hand one to either process. Each change is checked
 * ([RemoteChangeCheck]); a rejected one gives one `remote_change_result` per change and nothing else; an accepted one is
 * claimed by one `sager_net.db` transaction that also writes its settings ([RemoteChangeStore.claim]), then the
 * process that claimed it puts it into effect the way a local edit does, runs its actions in order, queues the result,
 * shows the notification, tells the open screens of both interfaces ([RemoteChangeSignal]) and checks the snapshot.
 *
 * Process death: the settings are stored with the claim or not at all; what follows the claim is recorded step by
 * step in the history row, under a lease. A row whose lease ran out (its process died) is resumed by the next process
 * that handles changes: the effects of the settings are applied again (idempotent), actions without a result run, and
 * the result (fixed event id) is queued once.
 *
 * Never throws; blocking (database, the applier): off the main thread.
 */
object RemoteChanges {

    private const val TAG = TelemetryQueue.TAG

    /** How long a claiming process owns its pending change before another may resume it. */
    private const val LEASE_MS = 10 * 60_000L

    /**
     * Debug builds only (RemoteProbe `remote_feed --es die <step>`): called at the steps a process death is tested at
     * (`claimed`, `effects`, `action:<name>`). Never set in a release build.
     */
    @Volatile
    internal var stepHook: ((String) -> Unit)? = null

    private fun step(name: String) = stepHook?.invoke(name)

    /** telemetry.db state keys of rejections already reported (one result per change and reason). */
    private const val KEY_REJECTED = "remote.rejected."
    private const val REJECTED_KEEP_MS = 30L * 24 * 60 * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000

    const val TYPE_RESULT = "remote_change_result"

    /** [handle]'s answer when the change could not be claimed for an error (not a rejection). */
    const val NOT_CLAIMED = "not claimed (error)"

    /** New rejected results a day at most (a sender without the key cannot fill the queue with them). */
    private const val REJECTED_PER_DAY = 20

    private val lock = Any()

    @Volatile
    private var ensured = false

    /** The store over `sager_net.db`, its tables created once per process. */
    @JvmStatic
    fun store(): RemoteChangeStore {
        val store = RemoteChangeStore(RoomSql(SagerDatabase.instance))
        if (!ensured) {
            store.ensure()
            ensured = true
        }
        return store
    }

    /** `last_n` of the `/v1/sync` request: per HWID (README step 4), the lowest of the request's HWIDs; 0 on failure. */
    @JvmStatic
    fun lastN(identities: List<TelemetryIdentity>): Long = try {
        store().lastNFor(identities.map { it.hwid })
    } catch (e: Throwable) {
        Log.w(TAG, "remote last_n not read", e)
        0L
    }

    /** The changes of a `/v1/sync` 200, in the server's order (ascending `n`). */
    @JvmStatic
    fun received(changes: List<TelemetryProtocol.SignedChange>) {
        try {
            synchronized(lock) {
                resumeStale()
                if (changes.isNotEmpty()) Log.i(TAG, "sync: ${changes.size} remote change(s) received")
                for (change in changes) {
                    // A change not claimed for an error must not be overtaken: a later one would move last_n past it
                    // and it would never be served again. The rest waits for the next sync.
                    if (handle(change) == NOT_CLAIMED) break
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "remote changes not handled", e)
        }
    }

    /** What became of one change, for the log and the debug probe. */
    @JvmStatic
    fun handle(signed: TelemetryProtocol.SignedChange): String {
        val store = try {
            store()
        } catch (e: Throwable) {
            Log.w(TAG, "remote change: sager_net.db unavailable", e)
            return NOT_CLAIMED
        }
        val verdict = RemoteChangeCheck.check(signed, checkState(store))
        return when (verdict) {
            is RemoteVerdict.Rejected -> {
                rejected(signed, verdict, store)
                "rejected ${verdict.reason}"
            }
            is RemoteVerdict.Accepted -> apply(verdict.change, store)
        }
    }

    private fun checkState(store: RemoteChangeStore): RemoteCheckState = RemoteCheckState(
        keys = Telemetry.keys(),
        pairs = Telemetry.identities(),
        lastN = store::lastN,
        known = store::known,
        nowMs = System.currentTimeMillis(),
        ownServers = ownServers().keys,
    )

    /** The servers of the own subscriptions by name (the first one of a name). */
    private fun ownServers(): Map<String, Long> {
        val result = LinkedHashMap<String, Long>()
        val own = SagerDatabase.groupDao.allGroups().filter(Telemetry::isOwnSubscription)
        for (group in own) {
            for (profile in SagerDatabase.proxyDao.getByGroup(group.id)) {
                val name = profile.outbound.name
                if (name.isNotEmpty() && name !in result) result[name] = profile.id
            }
        }
        return result
    }

    // ------------------------------------------------------------------------------------------------ rejected

    /**
     * spec «Подпись Удалённого изменения»: a line in the log and one `remote_change_result` (`rejected`, the reason, the
     * `kid` of the wrapper, `n` when the payload gave one) per change: a change the backend serves again (it keeps
     * serving one without a result) is not reported twice. Nothing else: no history, no `last_n`, no notification.
     */
    private fun rejected(signed: TelemetryProtocol.SignedChange, verdict: RemoteVerdict.Rejected, store: RemoteChangeStore) {
        // The kid comes from the unsigned wrapper: only the characters of the contract's pattern go to the log and the event.
        val kid = verdict.kid.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-" }.take(32)
        Logs.w("remote change ${verdict.id ?: "(no id)"} n=${verdict.n ?: "-"} kid=$kid rejected: ${verdict.reason}")
        // A known id was answered when it was accepted.
        if (verdict.reason == RemoteChangeCheck.REPLAY && verdict.id != null && runCatching { store.known(verdict.id) }.getOrDefault(false)) return
        val changeId = verdict.id ?: RemoteChangePlan.wrapperId(signed)
        // Per change AND reason: a tampered copy (bad_signature with a real id) must not hide the real reason of the true
        // change later (review R2-1). The reasons are the contract's fixed words.
        val key = KEY_REJECTED + verdict.reason + ":" + changeId
        val fields = JSONObject()
            .put("change_id", changeId)
            .put("status", RemoteChangePlan.REJECTED)
            .put("reasons", JSONArray().put(verdict.reason))
            .put("kid", kid)
        verdict.n?.let { fields.put("n", it) }
        // Its own event id: never the id of the result of the accepted change with the same (unverified) id.
        val event = TelemetryQueue.event(TYPE_RESULT, fields, RemoteChangePlan.rejectedEventId(verdict.reason, changeId))
        val now = System.currentTimeMillis()
        TelemetryQueue.withStore { queue ->
            queue.transaction {
                if (queue.get(key) != null) return@transaction
                if (!pruneRejected(queue, now)) {
                    Logs.w("remote change ${changeId}: more than $REJECTED_PER_DAY rejected today, not reported")
                    return@transaction
                }
                if (queue.insert(event.queued(), TelemetryQueue.now()) == TelemetryStore.Insert.QUEUED) queue.put(key, now.toString())
            }
        }
    }

    /**
     * Drops the dedupe keys past their retention (never earlier: a key evicted while its change can still be served would
     * let it be reported again) and says whether one more rejected result may be queued: at most [REJECTED_PER_DAY] in
     * 24 h, so the keys stay bounded and a sender without the key cannot fill the queue.
     */
    private fun pruneRejected(queue: TelemetryStore, now: Long): Boolean {
        val dated = queue.keysWithPrefix(KEY_REJECTED).map { it to (queue.get(it)?.toLongOrNull() ?: 0L) }
        var today = 0
        for ((key, at) in dated) {
            // A key from a clock that ran ahead more than a day is dropped (it cannot block results for weeks); one up to a
            // day ahead still counts, so stepping the clock back earns no new slots.
            if (at < now - REJECTED_KEEP_MS || at > now + DAY_MS) queue.put(key, null)
            else if (at > now - DAY_MS) today++
        }
        return today < REJECTED_PER_DAY
    }

    // ------------------------------------------------------------------------------------------------ accepted

    private fun apply(change: RemoteChange, store: RemoteChangeStore): String {
        val now = System.currentTimeMillis()
        val claimed = try {
            // PackageManager is asked before the write lock is taken.
            val installed = change.settings.split?.packages.orEmpty().filter(::installed).toSet()
            store.claim(change, now, LEASE_MS) { writeSettings(change) { it in installed } }
        } catch (e: Throwable) {
            // Busy (the other process holds the write lock past the timeout) or a write failed: nothing was stored,
            // the next /v1/sync serves it again.
            Log.w(TAG, "remote change ${change.id} not claimed", e)
            return NOT_CLAIMED
        }
        if (!claimed) {
            Log.i(TAG, "remote change ${change.id} n=${change.n}: taken by another process or known")
            return "taken"
        }
        Logs.i("remote change ${change.id} n=${change.n} claimed by ${TelemetryQueue.process}: settings stored")
        step("claimed")
        val row = store.row(change.id) ?: return "claimed, row gone"
        return finish(row, store)
    }

    /**
     * Inside the claim's transaction: reads the values in effect, writes the change's settings the way the local edit
     * stores them (TrafficModes lists and mode, SettingsRegistry entries), and returns the history record.
     */
    private fun writeSettings(change: RemoteChange, installed: (String) -> Boolean): JSONObject {
        val s = change.settings
        val diffs = JSONArray()
        fun diff(key: String, before: Any?, after: Any?) {
            diffs.put(JSONObject().put("key", key).put("before", before ?: JSONObject.NULL).put("after", after ?: JSONObject.NULL))
        }
        var dropped: List<String> = emptyList()
        var unapplied: List<String> = emptyList()
        if (s.split != null || s.trafficMode != null) {
            // As the local path (TrafficModeApplier.apply): the classic per-app list becomes the simple one first.
            TrafficModes.seedFromClassic()
            val current = RemoteChangePlan.Lists(TrafficModes.mode().key, TrafficModes.selectedApps(), TrafficModes.bypassApps())
            val applied = RemoteChangePlan.apply(current, s, installed)
            dropped = applied.dropped
            unapplied = applied.unapplied
            val after = applied.lists
            // A part not applied (no app for «Только выбранные») has no before → after row: nothing changed; it is
            // shown and reported from `unapplied`. With no row nothing is written either (finish then runs no
            // TrafficModeApplier.select): the fallback notice and the mode revision of the state in effect stay.
            val splitRow = s.split != null && "split_tunnel:${RemoteChangePlan.NO_APPS}" !in unapplied
            val modeRow = after.mode != current.mode || (s.trafficMode != null && unapplied.isEmpty())
            if (splitRow || modeRow) {
                if (after.selected != current.selected) TrafficModes.setSelectedApps(after.selected)
                if (after.bypass != current.bypass) TrafficModes.setBypassApps(after.bypass)
                TrafficModes.setFallbackNotice(false)
                TrafficModes.setMode(TrafficMode.of(after.mode))
                TrafficModes.bumpModeRevision()
            }
            if (splitRow) {
                val (before, now) = RemoteChangePlan.splitRow(RemoteChangePlan.split(current), RemoteChangePlan.split(after))
                diff("split_tunnel", before, now)
            }
            if (modeRow) diff("traffic_mode", current.mode, after.mode)
        }
        s.remoteDns?.let { diff("remote_dns", DataStore.remoteDns, it); DataStore.remoteDns = it }
        s.directDns?.let { diff("direct_dns", DataStore.directDns, it); DataStore.directDns = it }
        s.mtu?.let { diff("mtu", DataStore.vpnMtu, it); DataStore.vpnMtu = it }
        s.vpnIpv6?.let { diff("vpn_ipv6", DataStore.vpnIpv6, it); DataStore.vpnIpv6 = it }
        s.subAutoUpdate?.let { value ->
            diff("sub_auto_update", DataStore.subAutoUpdate, value)
            DataStore.subAutoUpdate = value
        }
        return JSONObject()
            .put("kid", change.kid)
            .put("n", change.n)
            .put("settings", diffs)
            .put("actions", RemoteChangePlan.actionsJson(change.actions))
            .put("dropped", JSONArray(dropped))
            .put("unapplied", JSONArray(unapplied))
            .put("results", JSONObject())
    }

    private fun installed(pkg: String): Boolean = try {
        app.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: Exception) {
        // Unknown: kept (the VPN ignores a package that is not installed).
        true
    }

    /**
     * Debug builds only (RemoteProbe `remote_resume`): every pending lease runs out now and the resume runs, under the
     * same lock as a feed. Only valid once the process that held the lease is gone (after a `die`).
     */
    internal fun resumeAllNow() = synchronized(lock) {
        store().expireLeases()
        resumeStale()
    }

    /** Resumes claimed changes whose process died before they were finished. */
    @JvmStatic
    fun resumeStale() {
        try {
            val store = store()
            val now = System.currentTimeMillis()
            for (id in store.stale(now)) {
                val row = store.takeOver(id, now, LEASE_MS) ?: continue
                Logs.w("remote change $id n=${row.n}: resumed after its process died")
                finish(row, store)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "remote changes not resumed", e)
        }
    }

    /** Everything after the claim, each step recorded; safe to run again on a resumed row. */
    private fun finish(row: RemoteChangeStore.Row, store: RemoteChangeStore): String {
        val record = row.record
        val keys = RemoteChangePlan.settingKeys(record)
        val left = RemoteChangePlan.remaining(record)
        val actions = RemoteChangePlan.actionsOf(record.optJSONArray("actions"))
        val results = record.optJSONObject("results") ?: JSONObject().also { record.put("results", it) }
        fun save(state: String = RemoteChangeStore.PENDING) {
            runCatching { store.update(row.id, record, state, System.currentTimeMillis() + LEASE_MS) }
                .onFailure { Log.w(TAG, "remote change ${row.id}: progress not stored", it) }
        }
        runBlocking {
            // The settings into effect, by the paths a local edit takes.
            var reloaded = false
            if (left.effects) {
                if ("traffic_mode" in keys || "split_tunnel" in keys) {
                    val result = TrafficModeApplier.select(app, TrafficModes.mode())
                    // A change of the plan reloads only a running service.
                    reloaded = result.change != io.nekohasekai.sagernet.simple.modes.ServiceChange.NONE &&
                        TrafficModeApplier.serviceRunning()
                }
                if (keys.any { it in CORE_KEYS } && !reloaded) {
                    reloaded = TrafficModeApplier.reloadForRemoteChange("remote change ${row.id}: settings written, reload of the running service")
                }
                if (left.ownIntervals) {
                    // spec: the own subscriptions follow the global interval (their own interval cleared; foreign ones
                    // keep theirs). Through GroupRepo, as every group write; idempotent, so a resumed change repeats it.
                    runCatching {
                        for (group in SagerDatabase.groupDao.allGroups()) {
                            if (!Telemetry.isOwnSubscription(group) || group.subOptions.updateInterval == 0) continue
                            group.subOptions.updateInterval = 0
                            GroupRepo.save(group)
                        }
                    }.onFailure { Log.w(TelemetryQueue.TAG, "remote change: own intervals not cleared", it) }
                    runCatching { SubscriptionScheduler.schedule() }
                }
                record.put("effects", true)
                record.put("reloaded", reloaded)
                save()
                step("effects")
            } else {
                reloaded = record.optBoolean("reloaded")
            }
            for (action in actions) {
                if (action.action !in left.actions || results.has(action.action)) continue
                val result = try {
                    if (action.action == RemoteChangeCheck.SEND_LOG) {
                        // C8's seam: the id of the log package it made (Crown-Log-Id), null while there is none.
                        RemoteLogRequest.request(row.id)?.let { logId ->
                            record.put("log_id", logId)
                            RemoteChangePlan.DONE
                        } ?: RemoteChangePlan.UNAVAILABLE
                    } else {
                        runAction(action, row.id, reloaded)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "remote action ${action.action} failed", e)
                    RemoteChangePlan.UNAVAILABLE
                }
                if (action.action == RemoteChangeCheck.RECONNECT && result == RemoteChangePlan.DONE) reloaded = true
                results.put(action.action, result)
                save()
                step("action:${action.action}")
            }
        }
        val dropped = RemoteChangePlan.strings(record.optJSONArray("dropped"))
        val unapplied = RemoteChangePlan.strings(record.optJSONArray("unapplied"))
        val resultMap = results.keys().asSequence().associateWith { results.optString(it) }
        val status = RemoteChangePlan.status(dropped, resultMap, unapplied)
        record.put("status", status)
        // The result first (fixed id: queued once however often this runs), then the notification and the screens.
        val fields = JSONObject()
            .put("change_id", row.id)
            .put("n", row.n)
            .put("kid", record.optString("kid"))
            .put("status", status)
            .put("reasons", JSONArray())
        val skipped = RemoteChangePlan.skipped(dropped, resultMap, unapplied)
        if (skipped.isNotEmpty()) fields.put("skipped", JSONArray(skipped.map { it.take(256) }))
        record.optString("log_id").takeIf { it.isNotEmpty() }?.let { fields.put("log_id", it) }
        TelemetryQueue.recordNow(TelemetryQueue.event(TYPE_RESULT, fields, RemoteChangePlan.resultEventId(row.id)))
        if (RemoteChangePlan.notifies(keys, actions) && !record.optBoolean("notified")) {
            RemoteChangeNotification.show(app, row.n, record)
            record.put("notified", true)
            save()
        }
        save(RemoteChangeStore.DONE)
        RemoteChangeSignal.send(app)
        Logs.i("remote change ${row.id} n=${row.n}: $status${if (skipped.isEmpty()) "" else " skipped=$skipped"}")
        // spec «Результат применения»: the snapshot is checked right after.
        runCatching { TelemetrySnapshot.checkNow("remote change") }
        return status
    }

    /** Keys the running core reads: written, the running service reloads. */
    private val CORE_KEYS = setOf("remote_dns", "direct_dns", "mtu", "vpn_ipv6")

    private suspend fun runAction(action: RemoteAction, changeId: String, reloaded: Boolean): String = when (action.action) {
        RemoteChangeCheck.UPDATE_SUBSCRIPTION -> {
            val groups = SagerDatabase.groupDao.allGroups()
                .filter { Telemetry.isOwnSubscription(it) && !it.archive && it.url.isNotBlank() }
            for (group in groups) {
                SubscriptionTelemetry.markRemote(group.id)
                if (app.isBgProcess) SubscriptionQueue.refreshGroup(group.id, false, foreground = false)
                else SubscriptionClient.refreshGroup(group.id, false)
            }
            if (groups.isEmpty()) RemoteChangePlan.UNAVAILABLE else RemoteChangePlan.DONE
        }

        RemoteChangeCheck.RECONNECT -> when {
            // The settings of the same change already reloaded the running service.
            reloaded -> RemoteChangePlan.DONE
            TrafficModeApplier.reloadForRemoteChange("remote change $changeId: reconnect") -> RemoteChangePlan.DONE
            else -> RemoteChangePlan.SERVICE_OFF
        }

        RemoteChangeCheck.SELECT_SERVER -> {
            val server = action.server
            val id = when {
                server == null -> 0L
                server.auto -> TrafficModeApplier.ensure(app).ids.auto
                else -> ownServers()[server.name] ?: 0L
            }
            if (id <= 0L) {
                RemoteChangePlan.UNAVAILABLE
            } else {
                // The choice is stored either way; the VPN is never started from here.
                TrafficModeApplier.selectServer(id)
                if (TrafficModeApplier.serviceRunning()) RemoteChangePlan.DONE else RemoteChangePlan.SERVICE_OFF
            }
        }

        RemoteChangeCheck.RUN_REPAIR -> if (RemoteRepair.start(changeId)) RemoteChangePlan.STARTED else RemoteChangePlan.UNAVAILABLE

        else -> RemoteChangePlan.UNAVAILABLE
    }

    /** Debug probe: a signed change (or a `{changes: [...]}` answer) from a file, through the real check. */
    @JvmStatic
    fun feed(json: String): String = try {
        val changes = TelemetryProtocol.parseSync(json)
            ?: JSONObject(json).let { listOf(TelemetryProtocol.SignedChange(it.getString("kid"), it.getString("payload"), it.getString("sig"))) }
        synchronized(lock) {
            resumeStale()
            changes.joinToString("; ") { handle(it) }
        }
    } catch (e: Throwable) {
        "not a signed change: ${e.javaClass.simpleName}"
    }
}
