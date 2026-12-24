package io.nekohasekai.sagernet.simple.telemetry

import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.nekohasekai.sagernet.BuildConfig
import org.json.JSONObject
import java.io.IOException

/**
 * The seam of remote changes (C7): what `/v1/sync` sends as `last_n` and where the changes it returns go. In C6 it only
 * counts them: C7 verifies and applies them here, inside the attempt, before the snapshot check, without changing the
 * attempt's steps.
 */
object TelemetrySync {

    /** `last_n` for the request: read from `sager_net.db` (per HWID, C7 [RemoteChanges.lastN]). */
    @JvmStatic
    fun lastN(identities: List<TelemetryIdentity>): Long = RemoteChanges.lastN(identities)

    /** The changes of a 200, in the server's order. C7: verify, apply, queue `remote_change_result`. */
    @JvmStatic
    fun received(changes: List<TelemetryProtocol.SignedChange>) = RemoteChanges.received(changes)
}

/**
 * The attempt of the one sender (design D6, D10; spec «Порядок попытки и ответы backend», «Маршрут отправки»,
 * «Включение и Прощальная отправка»), run by [TelemetryWork] in `:bg` only:
 * `/v1/sync` (the route is chosen here and kept) → the settings snapshot check → packets of events, oldest version first,
 * until the queue is empty → the pending log bundle ([TelemetryLogs.sendPending], C8). A farewell skips `/v1/sync` and
 * the snapshot, sends with the stored pairs and chooses the route on its first packet.
 *
 * Never holds `telemetry.db` across a request: each read and write is its own short [TelemetryQueue.withStore]. Never
 * throws. Logs outcomes and routes, never bodies or pairs.
 */
object TelemetrySender {

    /** What the work does next. */
    enum class Next {
        /** Nothing to retry (done, nothing to do, or waiting for `Retry-After`). */
        DONE,

        /** Retry with the normal pause (1 min → 1 h, then the periodic job). */
        RETRY,
    }

    /** What one attempt did, for the log and the debug probe. */
    class Report(
        @JvmField val next: Next,
        @JvmField val outcome: AttemptOutcome?,
        @JvmField val route: TelemetryPath?,
        @JvmField val sync: String?,
        @JvmField val packets: Int,
        @JvmField val events: Int,
        @JvmField val note: String,
    ) {
        override fun toString(): String =
            "next=$next outcome=${outcome?.key} route=${route?.key} sync=$sync packets=$packets events=$events $note".trim()
    }

    /** Packets per attempt at most: the backend's burst for one Device (`DEVICE_REQUESTS_BURST`); the next run goes on. */
    private const val MAX_PACKETS = 20

    private val lock = Any()

    /** One attempt now (blocking; attempts of this process run one at a time). Only `:bg` sends. */
    @JvmStatic
    fun attempt(trigger: String): Report = synchronized(lock) {
        val started = System.currentTimeMillis()
        val report = try {
            run(trigger)
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "telemetry attempt failed ($trigger)", e)
            Report(Next.RETRY, null, null, null, 0, 0, "error ${e.javaClass.simpleName}")
        }
        // C8: a log bundle this attempt could have sent but did not reach (an early stop): "later" for its button.
        if (TelemetryQueue.process == "bg") TelemetryQueue.withStore { LogBundles.attemptEnded(it, started, System.currentTimeMillis()) }
        Log.i(TelemetryQueue.TAG, "attempt ($trigger): $report")
        report
    }

    private fun idle(note: String) = Report(Next.DONE, null, null, null, 0, 0, note)

    private fun run(trigger: String): Report {
        if (!Telemetry.configured) return idle("no telemetry in this build")
        if (TelemetryQueue.process != "bg") return idle("not the :bg process")
        // Spec: the flag is reconciled at each send.
        TelemetrySwitch.reconcileNow("send")
        val gate = TelemetryQueue.withStore { store ->
            SenderState.openAttempt(store, TelemetryQueue.now(), BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_NAME, coreRef()) {
                TelemetryQueue.event(TYPE_FAREWELL).queued()
            }
        } ?: return Report(Next.RETRY, null, null, null, 0, 0, "queue unavailable")
        if (gate.farewellQueued) Log.i(TelemetryQueue.TAG, "farewell event was missing: queued now")

        if (gate.farewell && gate.farewellExpired) {
            endFarewell()
            return idle("farewell over 7 days: cleared")
        }
        if (!gate.enabled && !gate.farewell) {
            TelemetryWork.cancelPeriodic()
            return idle("telemetry off")
        }
        if (gate.mustWait) return idle("waiting for Retry-After")

        // Only pairs the contract accepts: one bad pair would make the backend refuse every packet.
        val identities = TelemetryProtocol.sendable(if (gate.enabled) Telemetry.identities() else TelemetryProtocol.parsePairs(gate.pairs))
        if (identities.isEmpty()) {
            if (gate.farewell) {
                // No pair to send with: nothing can ever go out, the farewell ends at once.
                endFarewell()
                return idle("farewell without pairs: cleared")
            }
            return idle("no identity pair the contract accepts (no shortUuid, or a HWID outside [a-zA-Z0-9=-]{10,64})")
        }
        val plan = TelemetryHttp.plan()
        var route: TelemetryHttp.Route? = null
        try {
            var syncNote: String? = null
            if (gate.enabled) {
                // Step 1: /v1/sync on the first path that gives an HTTP answer; that path serves the whole attempt.
                val lastN = TelemetrySync.lastN(identities)
                var answer: TelemetryProtocol.Answer? = null
                for (path in plan) {
                    val opened = TelemetryHttp.open(path) ?: continue
                    try {
                        // Each request carries the route it takes (contract `route`): the body is built per path.
                        val body = TelemetryProtocol.syncBody(identities, BuildConfig.VERSION_CODE.toLong(), lastN, path)
                        answer = TelemetryHttp.post(opened, "/v1/sync", body, gzip = false, maxBody = TelemetryProtocol.MAX_SYNC_BYTES, gzipped = true)
                        route = opened
                        break
                    } catch (e: IOException) {
                        Log.i(TelemetryQueue.TAG, "sync via ${path.key} failed: ${TelemetryHttp.describe(e)}")
                        opened.close()
                    }
                }
                if (answer == null) return failed(null, null, 0, 0, delivered = false)
                syncNote = answer.code.toString()
                when (val reaction = TelemetryProtocol.syncReaction(answer)) {
                    is TelemetryProtocol.SyncReaction.Changes -> TelemetrySync.received(reaction.changes)
                    is TelemetryProtocol.SyncReaction.Skip -> Log.i(TelemetryQueue.TAG, "sync answered ${reaction.code} ${reaction.error ?: ""}: step skipped")
                    is TelemetryProtocol.SyncReaction.Stop -> return wait(reaction.seconds, route?.path, syncNote, 0, 0, delivered = false)
                }
                // Step 2: the settings snapshot (spec: checked at each send). A snapshot that a newer one supersedes before
                // it went out is dropped: the first send after "telemetry on" carries one snapshot, not two.
                checkSnapshot()
                queueDropped()
            }

            // Step 3: packets until the queue is empty.
            var packets = 0
            var events = 0
            var delivered = false
            var rejected = false
            val split = TelemetryProtocol.PacketSplit()
            while (packets < MAX_PACKETS) {
                // Built for the attempt's route; a farewell still choosing it builds for its first path and rebuilds the
                // packet for each other path it tries (Packet.on).
                val next = nextPacket(identities, route?.path ?: plan.first(), split) ?: return Report(Next.RETRY, null, route?.path, syncNote, packets, events, "queue unavailable")
                val packet = next.packet ?: break
                var answer: TelemetryProtocol.Answer? = null
                val current = route
                if (current != null && current.path == TelemetryPath.DIRECT && TelemetryPath.DIRECT !in TelemetryHttp.plan()) {
                    // Another app's VPN took over (or Crown's went down) during the attempt: no more packets around it.
                    // The events stay; the next attempt plans afresh.
                    Log.i(TelemetryQueue.TAG, "direct route no longer allowed: attempt stops")
                    return failed(current.path, syncNote, packets, events, delivered)
                }
                if (current != null) {
                    try {
                        answer = TelemetryHttp.post(current, "/v1/events", packet.on(current.path).gzip, gzip = false, maxBody = TelemetryProtocol.MAX_ERROR_BYTES, gzipped = true)
                    } catch (e: IOException) {
                        Log.i(TelemetryQueue.TAG, "events via ${current.path.key} failed: ${TelemetryHttp.describe(e)}")
                    }
                } else {
                    // A farewell: the route is chosen on its first request.
                    for (path in plan) {
                        val opened = TelemetryHttp.open(path) ?: continue
                        try {
                            answer = TelemetryHttp.post(opened, "/v1/events", packet.on(path).gzip, gzip = false, maxBody = TelemetryProtocol.MAX_ERROR_BYTES, gzipped = true)
                            route = opened
                            break
                        } catch (e: IOException) {
                            Log.i(TelemetryQueue.TAG, "events via ${path.key} failed: ${TelemetryHttp.describe(e)}")
                            opened.close()
                        }
                    }
                }
                val reaction = TelemetryProtocol.eventsReaction(answer)
                // No answer (a reset during or after the body went too): a 503 without Retry-After, the events stay.
                if (answer == null) return failed(route?.path, syncNote, packets, events, delivered)
                packets++
                TelemetryQueue.withStore { SenderState.applyEvents(it, packet.seqs, reaction) }
                when (reaction) {
                    is TelemetryProtocol.EventsReaction.Delivered -> {
                        delivered = true
                        events += packet.seqs.size
                        split.delivered()
                    }
                    is TelemetryProtocol.EventsReaction.Rejected -> {
                        rejected = true
                        Log.w(TelemetryQueue.TAG, "packet of ${packet.seqs.size} events rejected: ${reaction.code} ${reaction.error ?: ""}")
                    }
                    is TelemetryProtocol.EventsReaction.Wait ->
                        return wait(reaction.seconds, route?.path, syncNote, packets, events, delivered, "events ${reaction.code} ${reaction.error ?: ""}")
                    is TelemetryProtocol.EventsReaction.Refused -> {
                        Log.w(TelemetryQueue.TAG, "packet of ${packet.seqs.size} events refused on the way: ${reaction.code}")
                        if (!split.refused(packet.seqs)) {
                            return finish(AttemptOutcome.REFUSED, Next.RETRY, route?.path, syncNote, packets, events, delivered, "events ${reaction.code}")
                        }
                    }
                    is TelemetryProtocol.EventsReaction.Keep -> {
                        Log.w(TelemetryQueue.TAG, "packet kept: ${reaction.code} ${reaction.error ?: "(no parsed body)"}")
                        val outcome = if (reaction.code in 400..499) AttemptOutcome.REFUSED else AttemptOutcome.UNREACHABLE
                        return finish(outcome, Next.RETRY, route?.path, syncNote, packets, events, delivered, "events ${reaction.code}")
                    }
                }
            }

            // Step 4 (C8): the pending log bundle, on the attempt's route (a farewell without events chooses it here).
            val log = TelemetryLogs.sendPending(route, plan)
            route = log.route

            val more = TelemetryQueue.withStore { it.size().first } ?: 0L
            if (gate.farewell && more == 0L && !log.waiting) {
                endFarewell()
                return Report(Next.DONE, AttemptOutcome.DELIVERED, route?.path, syncNote, packets, events, "farewell done ${log.note}".trim())
            }
            cleanVersions()
            val outcome = when {
                rejected -> AttemptOutcome.REJECTED
                split.aside.isNotEmpty() -> AttemptOutcome.REFUSED
                // C8: nothing answered this attempt (a farewell with only a waiting log bundle): not "delivered".
                route == null && log.waiting -> if (TelemetryHttp.noNetwork()) AttemptOutcome.NO_NETWORK else AttemptOutcome.UNREACHABLE
                else -> AttemptOutcome.DELIVERED
            }
            // Over MAX_PACKETS with more waiting, or a log bundle kept (507, no answer): the next run goes on soon.
            val again = more > 0 || log.waiting
            return finish(outcome, if (again) Next.RETRY else Next.DONE, route?.path, syncNote, packets, events, delivered, listOfNotNull(if (more > 0) "more waiting $more" else null, log.note.ifEmpty { null }).joinToString(" "))
        } finally {
            route?.close()
        }
    }

    private fun failed(path: TelemetryPath?, sync: String?, packets: Int, events: Int, delivered: Boolean): Report {
        val outcome = if (TelemetryHttp.noNetwork()) AttemptOutcome.NO_NETWORK else AttemptOutcome.UNREACHABLE
        return finish(outcome, Next.RETRY, path, sync, packets, events, delivered, "no answer")
    }

    private fun wait(seconds: Long?, path: TelemetryPath?, sync: String?, packets: Int, events: Int, delivered: Boolean, note: String = "sync"): Report {
        val now = System.currentTimeMillis()
        if (seconds != null) TelemetryQueue.withStore { SenderState.waitUntil(it, now, seconds) }
        // Without Retry-After: the normal pause. With it: no retry job, the gate holds every trigger until then.
        return finish(AttemptOutcome.WAITING, if (seconds == null) Next.RETRY else Next.DONE, path, sync, packets, events, delivered, "$note wait ${seconds ?: "-"} s")
    }

    private fun finish(
        outcome: AttemptOutcome,
        next: Next,
        path: TelemetryPath?,
        sync: String?,
        packets: Int,
        events: Int,
        delivered: Boolean,
        note: String,
    ): Report {
        TelemetryQueue.withStore { SenderState.finish(it, outcome, System.currentTimeMillis(), delivered) }
        return Report(next, outcome, path, sync, packets, events, note)
    }

    // ------------------------------------------------------------------------------------------------ steps

    private fun checkSnapshot() {
        val before = TelemetryQueue.withStore { it.get(SnapshotQueue.KEY_ID) }
        TelemetrySnapshot.checkNow("send")
        if (before == null) return
        TelemetryQueue.withStore { store ->
            store.transaction {
                if (store.get(SnapshotQueue.KEY_ID) != before) store.removeIds(listOf(before)) else 0
            }
        }?.takeIf { it > 0 }?.let { Log.i(TelemetryQueue.TAG, "an unsent settings snapshot was superseded by a newer one") }
    }

    /**
     * The dropped counters go out as one `queue_dropped` event; what it reports is taken off the counters only when it
     * is queued (one transaction). Drops its own insert causes (a full queue) stay counted for the next one.
     */
    private fun queueDropped() {
        val base = TelemetryQueue.event(TYPE_QUEUE_DROPPED)
        TelemetryQueue.withStore { store ->
            store.transaction {
                val dropped = store.dropped()
                if (!dropped.any) return@transaction
                val fields = JSONObject().put("age", dropped.age).put("overflow", dropped.overflow).put("rejected", dropped.rejected)
                val event = TelemetryEvent(base.id, base.type, base.process, base.t, base.mono, base.boot, base.vc, fields, base.net)
                if (store.insert(event.queued(), TelemetryQueue.now()) == TelemetryStore.Insert.QUEUED) store.subtractDropped(dropped)
            }
        }
    }

    private class NextPacket(val packet: TelemetryProtocol.Packet?)

    /** The packet of the oldest version's oldest events; broken rows are dropped as rejected. Null: the queue failed. */
    private fun nextPacket(identities: List<TelemetryIdentity>, path: TelemetryPath, split: TelemetryProtocol.PacketSplit): NextPacket? = TelemetryQueue.withStore { store ->
        // A few rounds at most: each round without a packet drops what blocked it.
        repeat(8) {
            val vc = store.oldestVersion(split.aside) ?: return@withStore NextPacket(null)
            val rows = store.oldestOf(vc, split.maxEvents, split.aside)
            val (vn, core) = if (vc == BuildConfig.VERSION_CODE.toLong()) {
                BuildConfig.VERSION_NAME to coreRef()
            } else {
                SenderState.version(store, vc)
            }
            val broken = mutableListOf<Long>()
            val packet = TelemetryProtocol.packet(header(identities, vc, vn, core, path), rows, broken, split.maxEvents)
            if (broken.isNotEmpty()) store.remove(broken, rejected = true)
            if (packet != null) return@withStore NextPacket(packet)
            // Only broken rows (dropped now) or one event over a packet limit alone: drop the first and look again.
            if (broken.isEmpty()) rows.firstOrNull()?.let { store.remove(listOf(it.seq), rejected = true) }
        }
        NextPacket(null)
    }

    private fun header(identities: List<TelemetryIdentity>, vc: Long, vn: String, core: String, path: TelemetryPath): TelemetryProtocol.Header {
        return TelemetryProtocol.Header(
            identities = identities,
            vc = vc,
            vn = vn,
            core = core,
            sdk = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER ?: "",
            model = Build.MODEL ?: "",
            abi = TelemetryStability.abi(),
            sentT = System.currentTimeMillis(),
            sentMono = SystemClock.elapsedRealtime(),
            boot = TelemetryQueue.bootCount(),
            route = path,
        )
    }


    private fun cleanVersions() {
        TelemetryQueue.withStore { store ->
            store.transaction {
                val keep = store.queuedVersions().toSet() + BuildConfig.VERSION_CODE.toLong()
                for (key in store.keysWithPrefix(SenderState.KEY_VERSION_PREFIX)) {
                    val vc = key.removePrefix(SenderState.KEY_VERSION_PREFIX).toLongOrNull()
                    if (vc == null || vc !in keep) store.put(key, null)
                }
            }
        }
    }

    private fun endFarewell() {
        val ended = TelemetryQueue.withStore { SenderState.endFarewell(it) } == true
        if (ended) {
            Log.i(TelemetryQueue.TAG, "farewell ended: queue, pairs and status cleared")
            TelemetryWork.cancelPeriodic()
            TelemetryLogs.cleanFiles(graceMs = 0)
        }
    }

    /** The short core ref of this build (as `setProcessStateSummary` and the crash events have it). */
    @JvmStatic
    fun coreRef(): String = BuildConfig.THRONE_CORE_REF.take(8)

    const val TYPE_QUEUE_DROPPED = SenderState.TYPE_QUEUE_DROPPED
    const val TYPE_FAREWELL = "farewell"
}
