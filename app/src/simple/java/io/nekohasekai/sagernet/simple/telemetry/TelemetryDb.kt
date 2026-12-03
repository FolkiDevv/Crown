package io.nekohasekai.sagernet.simple.telemetry

/** One open `telemetry.db` of this process. */
interface TelemetryHandle {
    val store: TelemetryStore

    /** SQLite reported a corruption on this handle since the last call (Android: the open helper's onCorruption). */
    fun takeCorruption(): Boolean

    fun close()
}

/** The file of the queue: how to open it (creating it when missing), delete it, and tell a damaged file. */
interface TelemetryFileOps {
    /** Opens the file at its path, creating it when missing, and checks its schema; throws when that fails. */
    fun open(): TelemetryHandle

    /** Deletes the file with its WAL, shared memory and journal, by path. */
    fun delete()

    /** [e] says the file itself is bad (corrupt, short, another schema), not a lock, a full disk or no access. */
    fun damaged(e: Throwable): Boolean
}

/**
 * A lock shared by the UI and `:bg` processes (on the device: an fcntl lock on a file next to the database) and the
 * generation of the file, which a re-creation bumps. Every use of the database holds it [shared]; only the
 * delete-and-create of a damaged file holds it [exclusive].
 */
interface TelemetryProcessLock {
    fun <T> shared(block: () -> T): T
    fun <T> exclusive(block: () -> T): T

    /** The current generation; read under either lock. */
    fun generation(): Long

    /** Next generation; under [exclusive] only. */
    fun bump()
}

/**
 * `telemetry.db` as both processes use it (design D5, ADR 0004; spec «Очередь телеметрии»: a damaged file is
 * re-created silently). Pure: the device gives it the Android open helper and a file lock, the JVM tests a JDBC
 * SQLite and an in-memory lock.
 *
 * The guards, as a race between two processes:
 * - every use runs under the shared process lock, after checking the generation: a file another process re-created
 *   is reopened by path, never written through the old (deleted) handle, and cannot be replaced during a use;
 * - a damage found in a use (or on open) drops this process's handle first (its transaction has already ended, so it
 *   holds no SQLite lock), then takes the exclusive process lock and judges the file AT THE PATH with a fresh open
 *   and `quick_check`: when another process already replaced it, the fresh file is kept; only a file that is damaged
 *   at the path too is deleted and created again, and the generation is bumped;
 * - right after a re-creation, still under the exclusive lock, [onRecreated] reconciles the "telemetry on" flag, so no
 *   write of either process lands in a new file that still says "off".
 * Never throws; [withStore] returns null when the queue cannot be used now. Not for the main thread.
 */
class TelemetryDb(
    private val ops: TelemetryFileOps,
    private val lock: TelemetryProcessLock,
    private val onRecreated: () -> Unit,
    private val log: (String, Throwable?) -> Unit,
    private val clock: () -> Long,
    private val reopenAfterMs: Long = 10_000L,
) {

    private sealed class Outcome {
        class Done(val value: Any?) : Outcome()
        object Unavailable : Outcome()
        class Damaged(val error: Throwable) : Outcome()
    }

    private val guard = Any()
    private var handle: TelemetryHandle? = null
    private var generation = Long.MIN_VALUE
    private var failedAt = Long.MIN_VALUE
    private var depth = 0

    /** Runs [block] on the store of the current file; null when it cannot run now. Nested calls reuse the outer use. */
    fun <T> withStore(block: (TelemetryStore) -> T): T? = synchronized(guard) {
        if (depth > 0) {
            // Inside another use (the reconciliation after a re-creation): the lock is held, the handle is current.
            val current = handle ?: return null
            return try {
                block(current.store)
            } catch (e: Throwable) {
                log("telemetry nested use failed", e)
                null
            }
        }
        depth++
        try {
            use(block)
        } finally {
            depth--
        }
    }

    private fun <T> use(block: (TelemetryStore) -> T): T? {
        for (attempt in 0..1) {
            val outcome = try {
                lock.shared { attempt(block) }
            } catch (e: Throwable) {
                log("telemetry lock failed", e)
                Outcome.Unavailable
            }
            when (outcome) {
                is Outcome.Done -> {
                    @Suppress("UNCHECKED_CAST")
                    return outcome.value as T
                }

                Outcome.Unavailable -> return null
                is Outcome.Damaged -> {
                    log("telemetry.db damaged", outcome.error)
                    if (attempt == 1 || !repair()) return null
                }
            }
        }
        return null
    }

    /** Under the shared lock: the current handle (reopened when another process re-created the file), then [block]. */
    private fun <T> attempt(block: (TelemetryStore) -> T): Outcome {
        val now = lock.generation()
        handle?.let { if (generation != now) closeHandle() }
        val current = handle ?: run {
            if (failedAt != Long.MIN_VALUE && clock() - failedAt < reopenAfterMs) return Outcome.Unavailable
            try {
                ops.open().also {
                    handle = it
                    generation = now
                    failedAt = Long.MIN_VALUE
                }
            } catch (e: Throwable) {
                if (ops.damaged(e)) return Outcome.Damaged(e)
                log("telemetry.db not opened", e)
                failedAt = clock()
                return Outcome.Unavailable
            }
        }
        return try {
            Outcome.Done(block(current.store))
        } catch (e: Throwable) {
            // The corruption flag counts even when the SQLite error was hidden by a later one (a failed endTransaction).
            if (current.takeCorruption() || ops.damaged(e)) {
                // Drop the handle before anything else: its transaction has ended, so this process holds no SQLite lock.
                closeHandle()
                Outcome.Damaged(e)
            } else {
                log("telemetry write failed", e)
                Outcome.Unavailable
            }
        }
    }

    /**
     * The file was found damaged: under the exclusive lock, judge the file at the path; delete and create it only when
     * it is damaged there too. True when a usable file is current.
     */
    internal fun repair(): Boolean = synchronized(guard) {
        closeHandle()
        try {
            lock.exclusive {
                val fresh = try {
                    ops.open()
                } catch (e: Throwable) {
                    if (!ops.damaged(e)) {
                        log("telemetry.db not judged", e)
                        return@exclusive false
                    }
                    null
                }
                if (fresh != null) {
                    val healthy = try {
                        fresh.store.healthy() && !fresh.takeCorruption()
                    } catch (e: Throwable) {
                        if (!ops.damaged(e) && !fresh.takeCorruption()) {
                            runCatching { fresh.close() }
                            log("telemetry.db not judged", e)
                            return@exclusive false
                        }
                        false
                    }
                    if (healthy) {
                        // Another process re-created it already: use that file, delete nothing.
                        handle = fresh
                        generation = lock.generation()
                        return@exclusive true
                    }
                    runCatching { fresh.close() }
                }
                ops.delete()
                val created = try {
                    ops.open()
                } catch (e: Throwable) {
                    log("telemetry.db not re-created", e)
                    lock.bump()
                    failedAt = clock()
                    return@exclusive false
                }
                try {
                    lock.bump()
                } catch (e: Throwable) {
                    runCatching { created.close() }
                    throw e
                }
                handle = created
                generation = lock.generation()
                log("telemetry.db re-created", null)
                depth++
                try {
                    onRecreated()
                } catch (e: Throwable) {
                    log("telemetry reconciliation after re-creation failed", e)
                } finally {
                    depth--
                }
                true
            }
        } catch (e: Throwable) {
            log("telemetry.db repair failed", e)
            false
        }
    }

    private fun closeHandle() {
        handle?.let { runCatching { it.close() } }
        handle = null
    }
}
