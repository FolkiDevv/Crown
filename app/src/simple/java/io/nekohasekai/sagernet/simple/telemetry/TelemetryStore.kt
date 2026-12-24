package io.nekohasekai.sagernet.simple.telemetry

/**
 * An event as the queue stores it (design D5): its unique [id], the versionCode [vc] of the app that recorded it (a
 * packet carries one version), the wall time [t], `elapsedRealtime` [mono] and `BOOT_COUNT` [boot] of the recording
 * (-1 when unknown), and the event's JSON [body] without `seq`, which the queue assigns.
 */
class QueuedEvent(
    @JvmField val id: String,
    @JvmField val vc: Long,
    @JvmField val t: Long,
    @JvmField val mono: Long,
    @JvmField val boot: Int,
    @JvmField val body: String,
) {
    /** The uncompressed size the 64 KiB and 5 MiB limits count: the body's UTF-8 bytes. */
    val size: Int get() = body.toByteArray(Charsets.UTF_8).size
}

/** A queued row, as the sender (C6) reads it. */
class QueueRow(
    @JvmField val seq: Long,
    @JvmField val id: String,
    @JvmField val vc: Long,
    @JvmField val t: Long,
    @JvmField val mono: Long,
    @JvmField val boot: Int,
    @JvmField val body: String,
    @JvmField val size: Int,
)

/** "Now" for the age limit: wall time, `elapsedRealtime` and `BOOT_COUNT` (-1 unknown). */
class TelemetryNow(@JvmField val t: Long, @JvmField val mono: Long, @JvmField val boot: Int)

/** The counters of events the queue dropped, for the later `queue_dropped` event (spec «Очередь телеметрии»). */
data class TelemetryDropped(val age: Long, val overflow: Long, val rejected: Long) {
    val any: Boolean get() = age > 0 || overflow > 0 || rejected > 0
}

/** What reconciling the "telemetry on" flag with the stored subscriptions did. */
enum class TelemetryTransition {
    /** No change. */
    NONE,

    /** Off → on: an own subscription appeared. */
    ON,

    /** On → off: the last own subscription is gone; the farewell send starts (C6). */
    OFF,
}

/**
 * The contents of `telemetry.db` (design D5, ADR 0004): the queue and a small key-value state (the "telemetry on" flag,
 * the identity pairs, the dropped counters; later batches add their own keys). Pure SQL over [TelemetrySql], so the JVM
 * tests run it on a real SQLite. Every write goes in one transaction. Exceptions go to the caller ([TelemetryQueue]
 * catches them all).
 */
class TelemetryStore(private val sql: TelemetrySql) {

    enum class Insert {
        /** Stored. */
        QUEUED,

        /** An event with this id is queued already (`INSERT OR IGNORE`). */
        DUPLICATE,

        /** Telemetry is off (no own subscription): nothing is written. */
        OFF,

        /** Over [MAX_EVENT_BYTES]: not queued, counted as rejected. */
        TOO_BIG,
    }

    companion object {
        /** 1: queue and state (C2); 2: table `latency` of the hourly delay aggregate (C4, [LatencyStore]). */
        const val VERSION = 2

        /** 7 days (design D5): inside the backend's 30-day `seen` window. */
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_EVENTS = 5000
        const val MAX_BYTES = 5L * 1024 * 1024
        const val MAX_EVENT_BYTES = 64 * 1024

        const val KEY_ENABLED = "enabled"

        /**
         * Wall ms of the last switch-on (`enabled` 0 -> 1, a new or re-created file included), set in the same
         * transaction: what happened before it (an exit record's death, an event file written then) is not queued.
         */
        const val KEY_ON_SINCE = "on_since"
        const val KEY_PAIRS = "pairs"
        const val KEY_DROPPED_AGE = "dropped_age"
        const val KEY_DROPPED_OVERFLOW = "dropped_overflow"
        const val KEY_DROPPED_REJECTED = "dropped_rejected"

        /** The schema of version 1; `seq` never repeats while the file lives (AUTOINCREMENT, ADR 0004). */
        @JvmField
        val SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS `queue` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`id` TEXT NOT NULL, `vc` INTEGER NOT NULL, `t` INTEGER NOT NULL, `mono` INTEGER NOT NULL, " +
                "`boot` INTEGER NOT NULL, `body` TEXT NOT NULL, `size` INTEGER NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `queue_id` ON `queue` (`id`)",
            "CREATE TABLE IF NOT EXISTS `state` (`key` TEXT PRIMARY KEY NOT NULL, `value` TEXT NOT NULL)",
        )

        /**
         * The newest-first rows to keep within [maxEvents] and [maxBytes]: returns the `seq` at and below which rows
         * go, or null when all fit. [rows] are (seq, size), newest first.
         */
        @JvmStatic
        fun overflowCut(rows: List<Pair<Long, Int>>, maxEvents: Int, maxBytes: Long): Long? {
            var count = 0
            var bytes = 0L
            for ((seq, size) in rows) {
                if (count + 1 > maxEvents || bytes + size > maxBytes) return seq
                count++
                bytes += size
            }
            return null
        }

        /**
         * An event recorded at ([t], [mono], [boot]) is older than [MAX_AGE_MS] at [now]: by `elapsedRealtime` within
         * the same boot (the wall clock may jump), by wall time across boots or when a boot count is unknown.
         */
        @JvmStatic
        fun expired(t: Long, mono: Long, boot: Int, now: TelemetryNow): Boolean =
            if (boot >= 0 && boot == now.boot) now.mono - mono > MAX_AGE_MS else now.t - t > MAX_AGE_MS
    }

    fun create() {
        for (statement in SCHEMA) sql.execute(statement)
        latency.create()
    }

    /** The migration of a file of version [from] (the open helper's onUpgrade): each version only adds. */
    fun upgrade(from: Int) {
        if (from < 2) latency.create()
    }

    /** The hourly delay aggregate in this file (C4). */
    val latency: LatencyStore get() = LatencyStore(sql)

    /** Reads every column this store uses; throws when the file holds another schema under our version. */
    fun check() {
        sql.query("SELECT `seq`, `id`, `vc`, `t`, `mono`, `boot`, `body`, `size` FROM `queue` LIMIT 0") { }
        sql.query("SELECT `key`, `value` FROM `state` LIMIT 0") { }
        sql.query("SELECT `window`, `server`, `source`, `ms`, `error` FROM `latency` LIMIT 0") { }
    }

    /** Our schema and `PRAGMA quick_check` says "ok"; throws or returns false for a damaged file. */
    fun healthy(): Boolean {
        check()
        return sql.query("PRAGMA quick_check(1)") { it.string(0) }.firstOrNull() == "ok"
    }

    // ------------------------------------------------------------------------------------------------ queue

    /**
     * Queues [event] when telemetry is on: one `INSERT OR IGNORE`, then the age and size limits, in one transaction.
     * [happenedAt]: wall ms of what the event tells of, when that is older than the event (an event file, an exit
     * record); before the last switch-on ([KEY_ON_SINCE]) it is refused like telemetry off.
     */
    fun insert(event: QueuedEvent, now: TelemetryNow, happenedAt: Long? = null): Insert = sql.transaction {
        if (!enabled()) return@transaction Insert.OFF
        if (happenedAt != null && happenedAt < (onSince() ?: Long.MIN_VALUE)) return@transaction Insert.OFF
        val size = event.size
        if (size > MAX_EVENT_BYTES) {
            addDropped(KEY_DROPPED_REJECTED, 1)
            return@transaction Insert.TOO_BIG
        }
        val inserted = sql.execute(
            "INSERT OR IGNORE INTO `queue` (`id`, `vc`, `t`, `mono`, `boot`, `body`, `size`) VALUES (?, ?, ?, ?, ?, ?, ?)",
            event.id, event.vc, event.t, event.mono, event.boot, event.body, size,
        )
        if (inserted == 0) return@transaction Insert.DUPLICATE
        trimAgeLocked(now)
        trimOverflowLocked()
        Insert.QUEUED
    }

    /** Drops events older than 7 days; returns how many. */
    fun trimAge(now: TelemetryNow): Int = sql.transaction { trimAgeLocked(now) }

    private fun trimAgeLocked(now: TelemetryNow): Int {
        // [expired] in SQL: same boot (known) -> by elapsedRealtime, otherwise by wall time.
        val dropped = sql.execute(
            "DELETE FROM `queue` WHERE CASE WHEN `boot` >= 0 AND `boot` = ? THEN ? - `mono` > ? ELSE ? - `t` > ? END",
            now.boot, now.mono, MAX_AGE_MS, now.t, MAX_AGE_MS,
        )
        if (dropped > 0) addDropped(KEY_DROPPED_AGE, dropped.toLong())
        return dropped
    }

    private fun trimOverflowLocked(): Int {
        val (count, bytes) = sql.query("SELECT COUNT(*), TOTAL(`size`) FROM `queue`") { it.long(0) to it.long(1) }
            .first()
        if (count <= MAX_EVENTS && bytes <= MAX_BYTES) return 0
        val rows = sql.query("SELECT `seq`, `size` FROM `queue` ORDER BY `seq` DESC") { it.long(0) to it.long(1).toInt() }
        val cut = overflowCut(rows, MAX_EVENTS, MAX_BYTES) ?: return 0
        val dropped = sql.execute("DELETE FROM `queue` WHERE `seq` <= ?", cut)
        if (dropped > 0) addDropped(KEY_DROPPED_OVERFLOW, dropped.toLong())
        return dropped
    }

    /** The oldest [limit] queued events, oldest first. */
    fun oldest(limit: Int): List<QueueRow> = sql.query(
        "SELECT `seq`, `id`, `vc`, `t`, `mono`, `boot`, `body`, `size` FROM `queue` ORDER BY `seq` LIMIT ?", limit,
    ) { QueueRow(it.long(0), it.string(1)!!, it.long(2), it.long(3), it.long(4), it.long(5).toInt(), it.string(6)!!, it.long(7).toInt()) }

    /** Removes the events with these [seqs] (sent, or refused by the backend: then [rejected] counts them). */
    fun remove(seqs: Collection<Long>, rejected: Boolean = false): Int = sql.transaction {
        var removed = 0
        for (seq in seqs) removed += sql.execute("DELETE FROM `queue` WHERE `seq` = ?", seq)
        if (rejected && removed > 0) addDropped(KEY_DROPPED_REJECTED, removed.toLong())
        removed
    }

    /**
     * Queues [event] whatever the flag says (C6: the `farewell` event, written while telemetry is off): one
     * `INSERT OR IGNORE` and the limits, like [insert]. False when it is over 64 KiB or its id is queued already.
     */
    fun insertIgnoringFlag(event: QueuedEvent, now: TelemetryNow? = null): Boolean = sql.transaction {
        val size = event.size
        if (size > MAX_EVENT_BYTES) return@transaction false
        val inserted = sql.execute(
            "INSERT OR IGNORE INTO `queue` (`id`, `vc`, `t`, `mono`, `boot`, `body`, `size`) VALUES (?, ?, ?, ?, ?, ?, ?)",
            event.id, event.vc, event.t, event.mono, event.boot, event.body, size,
        )
        if (inserted > 0) {
            now?.let { trimAgeLocked(it) }
            trimOverflowLocked()
        }
        inserted > 0
    }

    /** Removes the queued events with these [ids] (not counted as dropped). */
    fun removeIds(ids: Collection<String>): Int = sql.transaction {
        var removed = 0
        for (id in ids) removed += sql.execute("DELETE FROM `queue` WHERE `id` = ?", id)
        removed
    }

    /**
     * The versionCode of the oldest queued event; null for an empty queue. Packets go oldest version first (C6).
     * [except]: the `seq` of events to pass over (a few).
     */
    fun oldestVersion(except: Collection<Long> = emptyList()): Long? =
        sql.query("SELECT `vc` FROM `queue` WHERE `seq` NOT IN (${except.joinToString(",")}) ORDER BY `seq` LIMIT 1") { it.long(0) }.firstOrNull()

    /** The oldest [limit] queued events of version [vc], oldest first, without [except]. */
    fun oldestOf(vc: Long, limit: Int, except: Collection<Long> = emptyList()): List<QueueRow> = sql.query(
        "SELECT `seq`, `id`, `vc`, `t`, `mono`, `boot`, `body`, `size` FROM `queue` " +
            "WHERE `vc` = ? AND `seq` NOT IN (${except.joinToString(",")}) ORDER BY `seq` LIMIT ?",
        vc, limit,
    ) { QueueRow(it.long(0), it.string(1)!!, it.long(2), it.long(3), it.long(4), it.long(5).toInt(), it.string(6)!!, it.long(7).toInt()) }

    /** Whether an event with [id] is queued. */
    fun contains(id: String): Boolean =
        sql.query("SELECT 1 FROM `queue` WHERE `id` = ? LIMIT 1", id) { it.long(0) }.isNotEmpty()

    /** Deletes the state keys starting with [prefix] (C6: remembered versions). */
    fun removeKeysWithPrefix(prefix: String): Int =
        sql.execute("DELETE FROM `state` WHERE substr(`key`, 1, ?) = ?", prefix.length, prefix)

    /** The state keys starting with [prefix]. */
    fun keysWithPrefix(prefix: String): List<String> =
        sql.query("SELECT `key` FROM `state` WHERE substr(`key`, 1, ?) = ?", prefix.length, prefix) { it.string(0)!! }

    /** The distinct versionCodes of the queued events. */
    fun queuedVersions(): List<Long> = sql.query("SELECT DISTINCT `vc` FROM `queue`") { it.long(0) }

    /** Empties the queue (the end of a farewell, C6); `seq` keeps counting. */
    fun clearQueue(): Int = sql.execute("DELETE FROM `queue`")

    /** Queued events and their bytes. */
    fun size(): Pair<Long, Long> =
        sql.query("SELECT COUNT(*), TOTAL(`size`) FROM `queue`") { it.long(0) to it.long(1) }.first()

    // ------------------------------------------------------------------------------------------------ state

    fun get(key: String): String? =
        sql.query("SELECT `value` FROM `state` WHERE `key` = ?", key) { it.string(0) }.firstOrNull()

    fun put(key: String, value: String?) {
        if (value == null) {
            sql.execute("DELETE FROM `state` WHERE `key` = ?", key)
        } else {
            sql.execute("INSERT OR REPLACE INTO `state` (`key`, `value`) VALUES (?, ?)", key, value)
        }
    }

    fun enabled(): Boolean = get(KEY_ENABLED) == "1"

    /** [KEY_ON_SINCE], or null in a file switched on by a build before it (nothing is cut then). */
    fun onSince(): Long? = get(KEY_ON_SINCE)?.toLongOrNull()

    /** The flag was ever reconciled in this file; a new file (or one whose maker died first) has no flag yet. */
    fun reconciled(): Boolean = get(KEY_ENABLED) != null

    /** The identity pairs (JSON) stored while an own subscription was there; the farewell (C6) sends with them. */
    fun pairs(): String? = get(KEY_PAIRS)

    private fun addDropped(key: String, count: Long) {
        sql.execute("INSERT OR IGNORE INTO `state` (`key`, `value`) VALUES (?, '0')", key)
        sql.execute("UPDATE `state` SET `value` = CAST(`value` AS INTEGER) + ? WHERE `key` = ?", count, key)
    }

    fun dropped(): TelemetryDropped {
        fun count(key: String) = get(key)?.toLongOrNull() ?: 0L
        return TelemetryDropped(count(KEY_DROPPED_AGE), count(KEY_DROPPED_OVERFLOW), count(KEY_DROPPED_REJECTED))
    }

    /** Adds [counts] to the dropped counters (a refused `queue_dropped` gives its counts back). */
    fun addDropped(counts: TelemetryDropped) = sql.transaction {
        if (counts.age > 0) addDropped(KEY_DROPPED_AGE, counts.age)
        if (counts.overflow > 0) addDropped(KEY_DROPPED_OVERFLOW, counts.overflow)
        if (counts.rejected > 0) addDropped(KEY_DROPPED_REJECTED, counts.rejected)
    }

    /** The bodies of the queued events with these [seqs] (missing ones are skipped). */
    fun bodies(seqs: Collection<Long>): List<String> =
        seqs.flatMap { seq -> sql.query("SELECT `body` FROM `queue` WHERE `seq` = ?", seq) { it.string(0) }.filterNotNull() }

    /** Takes [reported] (a `queue_dropped` event now queued) off the dropped counters; later drops stay counted. */
    fun subtractDropped(reported: TelemetryDropped) = sql.transaction {
        val now = dropped()
        put(KEY_DROPPED_AGE, (now.age - reported.age).takeIf { it > 0 }?.toString())
        put(KEY_DROPPED_OVERFLOW, (now.overflow - reported.overflow).takeIf { it > 0 }?.toString())
        put(KEY_DROPPED_REJECTED, (now.rejected - reported.rejected).takeIf { it > 0 }?.toString())
    }

    /** Reads and zeroes the dropped counters (the end of a farewell). */
    fun takeDropped(): TelemetryDropped = sql.transaction {
        val dropped = dropped()
        put(KEY_DROPPED_AGE, null)
        put(KEY_DROPPED_OVERFLOW, null)
        put(KEY_DROPPED_REJECTED, null)
        dropped
    }

    /**
     * Sets the "telemetry on" flag from [own] (an own subscription is stored) in one transaction, so of two processes
     * reconciling at once only one sees the change. [pairs] (JSON) replace the stored ones while [own]; when the last
     * own subscription goes, the stored pairs stay for the farewell.
     */
    fun reconcile(own: Boolean, pairs: String?, nowWall: Long = System.currentTimeMillis()): TelemetryTransition = sql.transaction {
        val was = enabled()
        if (own) {
            if (pairs != null && pairs != pairs()) put(KEY_PAIRS, pairs)
            if (was) TelemetryTransition.NONE else {
                put(KEY_ENABLED, "1")
                // Before this moment nothing is queued from an exit record or an event file (spec «События стабильности»).
                put(KEY_ON_SINCE, nowWall.toString())
                // C5: a new period of telemetry, the backend may not know this device: the next check queues a snapshot.
                SnapshotQueue.forget(this)
                // C6: a farewell that ran is cancelled; its unsent `farewell` event goes, the queue stays.
                SenderState.cancelFarewell(this)
                TelemetryTransition.ON
            }
        } else if (was) {
            put(KEY_ENABLED, "0")
            // C6: the Прощальная отправка starts (its event is queued by TelemetrySwitch right after this transaction).
            SenderState.startFarewell(this, nowWall)
            TelemetryTransition.OFF
        } else {
            // Off and staying off: still written once, so the file counts as reconciled.
            if (!reconciled()) put(KEY_ENABLED, "0")
            TelemetryTransition.NONE
        }
    }

    /** All rows run in [block] in one transaction (C6: take the counters and queue `queue_dropped` together). */
    fun <T> transaction(block: () -> T): T = sql.transaction(block)
}
