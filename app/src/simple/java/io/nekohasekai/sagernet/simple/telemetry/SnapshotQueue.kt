package io.nekohasekai.sagernet.simple.telemetry

/**
 * When a Снимок настроек is queued (spec «Снимок настроек»): its hash differs from the last queued one, or a day has
 * passed since it (also when the clock went back). Comparing and queuing are one `telemetry.db` transaction, so of two
 * processes checking at once only one queues an unchanged snapshot. The hash and time live in the store's state;
 * nothing is remembered while telemetry is off. Pure over [TelemetryStore]: the JVM tests run it on a real SQLite.
 */
object SnapshotQueue {

    const val KEY_HASH = "snapshot_hash"
    const val KEY_AT = "snapshot_at"

    /** The id of the last queued snapshot: the sender (C6) drops it from the queue when a newer one supersedes it unsent. */
    const val KEY_ID = "snapshot_id"

    const val DAY_MS = 24L * 60 * 60 * 1000

    enum class Outcome {
        /** A new snapshot is queued. */
        QUEUED,

        /** Same hash, queued less than a day ago. */
        UNCHANGED,

        /** Telemetry is off: nothing queued, nothing remembered. */
        OFF,

        /** The queue refused it (over 64 KiB). */
        TOO_BIG,
    }

    /** A snapshot with [hash] is due at wall time [now] after [storedHash] was queued at [storedAt]. */
    @JvmStatic
    fun due(storedHash: String?, storedAt: Long?, hash: String, now: Long): Boolean =
        storedHash != hash || storedAt == null || now - storedAt >= DAY_MS || now < storedAt

    /** Queues the snapshot [event] makes when it is [due]; [event] is only called then. */
    @JvmStatic
    fun offer(store: TelemetryStore, hash: String, now: TelemetryNow, event: () -> QueuedEvent): Outcome =
        store.transaction {
            if (!store.enabled()) return@transaction Outcome.OFF
            if (!due(store.get(KEY_HASH), store.get(KEY_AT)?.toLongOrNull(), hash, now.t)) {
                return@transaction Outcome.UNCHANGED
            }
            val queued = event()
            when (store.insert(queued, now)) {
                TelemetryStore.Insert.QUEUED, TelemetryStore.Insert.DUPLICATE -> {
                    store.put(KEY_HASH, hash)
                    store.put(KEY_AT, now.t.toString())
                    store.put(KEY_ID, queued.id)
                    Outcome.QUEUED
                }
                TelemetryStore.Insert.OFF -> Outcome.OFF
                TelemetryStore.Insert.TOO_BIG -> Outcome.TOO_BIG
            }
        }

    /** Forgets the last snapshot, so the next check queues one whatever the hash (telemetry went on). */
    @JvmStatic
    fun forget(store: TelemetryStore) = store.transaction {
        store.put(KEY_HASH, null)
        store.put(KEY_AT, null)
    }
}
