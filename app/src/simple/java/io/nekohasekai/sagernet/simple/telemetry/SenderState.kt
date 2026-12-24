package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject

/** How the last attempt ended (the status screen, spec «Статус телеметрии в простом интерфейсе»). */
enum class AttemptOutcome(@JvmField val key: String) {
    /** Everything due went out (also: nothing was waiting). */
    DELIVERED("delivered"),

    /** No network at the end of a failed attempt. */
    NO_NETWORK("no_network"),

    /** No HTTP answer on any route, or an answer of a broken server or proxy (a 5xx, a 200 with a proxy's page). */
    UNREACHABLE("unreachable"),

    /** The backend asked to wait (429, 503 with or without `Retry-After`). */
    WAITING("waiting"),

    /** The server answered with a refusal that keeps the events (403 of the proxy's protection, 401, 404). */
    REFUSED("refused"),

    /** The backend refused events (400, 413, 422): they were dropped and counted. */
    REJECTED("rejected"),
    ;

    companion object {
        @JvmStatic
        fun of(key: String?): AttemptOutcome? = entries.firstOrNull { it.key == key }
    }
}

/** The status of delivery as the screen shows it; all times are wall ms, null when there was none. */
data class SenderStatus(
    val lastAttemptT: Long?,
    val lastOutcome: AttemptOutcome?,
    val lastDeliveryT: Long?,
    val waiting: Long,
    val farewell: Boolean,
    /** Telemetry is on (an own subscription is stored). */
    val enabled: Boolean,
)

/**
 * The sender's part of `telemetry.db` state (design D5: "время и итог последних попыток"; spec «Включение и Прощальная
 * отправка»). Pure over [TelemetryStore]; the JVM tests run it on a real SQLite. Every function is one transaction and
 * none of them touches the network: the caller never holds the queue across a request.
 */
object SenderState {

    const val KEY_LAST_ATTEMPT_T = "send_last_attempt_t"
    const val KEY_LAST_OUTCOME = "send_last_outcome"
    const val KEY_LAST_DELIVERY_T = "send_last_delivery_t"

    /** Wall ms before which nothing is sent (`Retry-After` of 429/503, at most a day ahead). */
    const val KEY_NOT_BEFORE = "send_not_before"

    /** A farewell runs since this wall ms (the last own subscription went); its `farewell` event's id. */
    const val KEY_FAREWELL_SINCE = "farewell_since"
    const val KEY_FAREWELL_ID = "farewell_id"

    /** The versionName and core of an app version whose events may still wait: `ver.<vc>` -> `{"vn":…,"core":…}`. */
    const val KEY_VERSION_PREFIX = "ver."

    /** A farewell gives up after this long and clears everything (spec: "через 7 дней"). */
    const val FAREWELL_MS = TelemetryStore.MAX_AGE_MS

    /** A foreground start triggers an attempt only if the last one was over this long ago (spec, D6). */
    const val FOREGROUND_GAP_MS = 60_000L

    // ------------------------------------------------------------------------------------------------ status

    @JvmStatic
    fun status(store: TelemetryStore): SenderStatus = store.transaction {
        SenderStatus(
            lastAttemptT = store.get(KEY_LAST_ATTEMPT_T)?.toLongOrNull(),
            lastOutcome = AttemptOutcome.of(store.get(KEY_LAST_OUTCOME)),
            lastDeliveryT = store.get(KEY_LAST_DELIVERY_T)?.toLongOrNull(),
            waiting = store.size().first,
            farewell = farewellPending(store),
            enabled = store.enabled(),
        )
    }

    /** The attempt that ended at [now] had [outcome]; [delivered]: at least one packet went out. */
    @JvmStatic
    fun finish(store: TelemetryStore, outcome: AttemptOutcome, now: Long, delivered: Boolean) = store.transaction {
        store.put(KEY_LAST_ATTEMPT_T, now.toString())
        store.put(KEY_LAST_OUTCOME, outcome.key)
        if (delivered || outcome == AttemptOutcome.DELIVERED) store.put(KEY_LAST_DELIVERY_T, now.toString())
    }

    /** No attempt within [FOREGROUND_GAP_MS] of [now] (a clock that went back counts as long ago). */
    @JvmStatic
    fun foregroundDue(store: TelemetryStore, now: Long): Boolean {
        val last = store.get(KEY_LAST_ATTEMPT_T)?.toLongOrNull() ?: return true
        return now - last > FOREGROUND_GAP_MS || now < last
    }

    /**
     * What the answer [reaction] to the packet of [seqs] does to the queue (D10): a parsed 200 removes exactly those
     * events, 400/413/422 remove them as rejected (`queue_dropped.rejected`), anything else keeps them. Returns how many
     * were removed.
     */
    @JvmStatic
    fun applyEvents(store: TelemetryStore, seqs: List<Long>, reaction: TelemetryProtocol.EventsReaction): Int = when (reaction) {
        is TelemetryProtocol.EventsReaction.Delivered -> store.remove(seqs)
        is TelemetryProtocol.EventsReaction.Rejected -> store.transaction {
            // A refused `queue_dropped` gives its counts back: they go out again with the next one.
            val reported = store.bodies(seqs).mapNotNull(::droppedCounts)
            val removed = store.remove(seqs, rejected = true)
            for (counts in reported) store.addDropped(counts)
            removed
        }
        is TelemetryProtocol.EventsReaction.Wait, is TelemetryProtocol.EventsReaction.Refused, is TelemetryProtocol.EventsReaction.Keep -> 0
    }

    /** The counts a queued `queue_dropped` event reports; null for any other event. */
    private fun droppedCounts(body: String): TelemetryDropped? = try {
        val json = JSONObject(body)
        if (json.optString("type") != TYPE_QUEUE_DROPPED) {
            null
        } else {
            TelemetryDropped(json.optLong("age"), json.optLong("overflow"), json.optLong("rejected"))
        }
    } catch (e: Exception) {
        null
    }

    const val TYPE_QUEUE_DROPPED = "queue_dropped"

    // ------------------------------------------------------------------------------------------------ the attempt

    /** What an attempt found when it began. */
    data class AttemptGate(
        val enabled: Boolean,
        val farewell: Boolean,
        val farewellExpired: Boolean,
        val mustWait: Boolean,
        val pairs: String?,
        /** The farewell's event was missing and is queued now. */
        val farewellQueued: Boolean,
    )

    /**
     * The first step of an attempt, one transaction at [now]: remember this version's name and core (for its events
     * sent after an update), drop events over 7 days old (spec «Очередь телеметрии»: never sent, counted), read the
     * gate. A farewell whose `farewell` event is missing gets it here ([farewellEvent]), once: the event is queued
     * when the flag goes off, but an attempt can run between the flag's transaction and that, or the process can die
     * in between; without it the farewell would end without its event.
     */
    @JvmStatic
    fun openAttempt(store: TelemetryStore, now: TelemetryNow, vc: Long, vn: String, core: String, farewellEvent: () -> QueuedEvent): AttemptGate =
        store.transaction {
            if (store.enabled() || farewellPending(store)) rememberVersion(store, vc, vn, core)
            store.trimAge(now)
            val farewell = farewellPending(store)
            val expired = farewellExpired(store, now.t)
            val queued = farewell && !expired && store.get(KEY_FAREWELL_ID) == null && queueFarewell(store, farewellEvent())
            AttemptGate(store.enabled(), farewell, expired, mustWait(store, now.t), store.pairs(), queued)
        }

    // ------------------------------------------------------------------------------------------------ Retry-After

    /** Nothing is sent before [now] + [seconds] (already cut to a day). */
    @JvmStatic
    fun waitUntil(store: TelemetryStore, now: Long, seconds: Long) =
        store.put(KEY_NOT_BEFORE, (now + seconds * 1000).toString())

    /** An attempt at [now] must wait: the `Retry-After` moment is ahead (a value over a day ahead is a clock jump: ignored). */
    @JvmStatic
    fun mustWait(store: TelemetryStore, now: Long): Boolean {
        val until = store.get(KEY_NOT_BEFORE)?.toLongOrNull() ?: return false
        return until > now && until - now <= TelemetryProtocol.MAX_RETRY_AFTER_S * 1000
    }

    // ------------------------------------------------------------------------------------------------ versions

    /** Remembers this app version's name and core for packets of its events sent after an update. */
    @JvmStatic
    fun rememberVersion(store: TelemetryStore, vc: Long, vn: String, core: String) {
        val value = JSONObject().put("vn", vn).put("core", core).toString()
        if (store.get(KEY_VERSION_PREFIX + vc) != value) store.put(KEY_VERSION_PREFIX + vc, value)
    }

    /** The versionName and core of [vc]; ("", "") when it was never remembered (a version before this batch). */
    @JvmStatic
    fun version(store: TelemetryStore, vc: Long): Pair<String, String> = try {
        val json = JSONObject(store.get(KEY_VERSION_PREFIX + vc) ?: "{}")
        json.optString("vn") to json.optString("core")
    } catch (e: Exception) {
        "" to ""
    }

    // ------------------------------------------------------------------------------------------------ farewell

    /** Telemetry is off and a farewell has not ended. */
    @JvmStatic
    fun farewellPending(store: TelemetryStore): Boolean =
        !store.enabled() && store.get(KEY_FAREWELL_SINCE) != null

    /** The farewell began more than [FAREWELL_MS] before [now] (or the clock went back past its start). */
    @JvmStatic
    fun farewellExpired(store: TelemetryStore, now: Long): Boolean {
        val since = store.get(KEY_FAREWELL_SINCE)?.toLongOrNull() ?: return false
        return now - since > FAREWELL_MS || now < since - FAREWELL_MS
    }

    /**
     * The last own subscription went (TelemetryStore.reconcile, ON -> OFF, same transaction): the farewell starts at
     * [now]. Its `farewell` event comes with [queueFarewell], after the flag's transaction.
     */
    @JvmStatic
    fun startFarewell(store: TelemetryStore, now: Long) {
        store.put(KEY_FAREWELL_SINCE, now.toString())
        store.put(KEY_FAREWELL_ID, null)
    }

    /**
     * Queues the `farewell` [event] while the farewell still runs (not when an own subscription came back meanwhile):
     * the one event written with telemetry off. Returns whether it is queued.
     */
    @JvmStatic
    fun queueFarewell(store: TelemetryStore, event: QueuedEvent): Boolean = store.transaction {
        if (!farewellPending(store) || store.get(KEY_FAREWELL_ID) != null) return@transaction false
        val queued = store.insertIgnoringFlag(event)
        if (queued) store.put(KEY_FAREWELL_ID, event.id)
        queued
    }

    /**
     * An own subscription came back (TelemetryStore.reconcile, OFF -> ON, same transaction): the farewell is cancelled,
     * its unsent `farewell` event goes, the queue stays (spec «Подписка вернулась»).
     */
    @JvmStatic
    fun cancelFarewell(store: TelemetryStore) {
        store.get(KEY_FAREWELL_ID)?.let { store.removeIds(listOf(it)) }
        store.put(KEY_FAREWELL_ID, null)
        store.put(KEY_FAREWELL_SINCE, null)
    }

    /**
     * The farewell ended (everything sent, or [FAREWELL_MS] passed): the queue, the pairs, the dropped counters, the
     * status and the farewell go; the file stays. False when telemetry came back on meanwhile (nothing is cleared).
     */
    @JvmStatic
    fun endFarewell(store: TelemetryStore): Boolean = store.transaction {
        if (!farewellPending(store)) return@transaction false
        store.clearQueue()
        store.put(TelemetryStore.KEY_PAIRS, null)
        store.takeDropped()
        // C8: the pending log bundle and the last answer go too (its file: TelemetryLogs.cleanFiles).
        for (key in listOf(KEY_LAST_ATTEMPT_T, KEY_LAST_OUTCOME, KEY_LAST_DELIVERY_T, KEY_NOT_BEFORE, KEY_FAREWELL_ID, KEY_FAREWELL_SINCE, LogBundles.KEY_PENDING, LogBundles.KEY_LAST)) {
            store.put(key, null)
        }
        store.removeKeysWithPrefix(KEY_VERSION_PREFIX)
        true
    }
}
