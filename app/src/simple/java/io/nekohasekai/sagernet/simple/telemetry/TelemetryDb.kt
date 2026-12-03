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
 * - the generation is bumped BEFORE the delete: a process that dies halfway leaves the other one a new generation, so it
 *   reopens the path (and repairs a damaged file itself) instead of writing on into a file that is gone;
 * - a file without the "telemetry on" flag (just re-created, or created by an open after the re-creating process
 *   died) is reconciled by [onNewFile] at once, before any write of this process lands in a file that says "off";
 * - a handle is never closed once its file may have been replaced (it is kept for the life of the process instead):
 *   SQLite before about 3.18 (Android 7-8) checkpoints and deletes `-wal`/`-shm` BY PATH when the last connection to a
 *   database closes, and those would be the new file's. Only a re-creation retires one, so few are kept; a handle
 *   dropped with the generation unchanged under the lock (a damage found in a use) is closed.
 * Never throws; [withStore] returns null when the queue cannot be used now. Not for the main thread.
 */
class TelemetryDb(
    private val ops: TelemetryFileOps,
    private val lock: TelemetryProcessLock,
    /** Reconciles the "telemetry on" flag of a file without it (runs as a use nested in the current one). */
    private val onNewFile: () -> Unit,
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

    /** Handles of files that may have been replaced: never closed (see the class comment), only kept. */
    private val retired = ArrayList<TelemetryHandle>()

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
        handle?.let { if (generation != now) retireHandle() }
        var opened = false
        val current = handle ?: run {
            if (failedAt != Long.MIN_VALUE && clock() - failedAt < reopenAfterMs) return Outcome.Unavailable
            try {
                ops.open().also {
                    handle = it
                    generation = now
                    failedAt = Long.MIN_VALUE
                    opened = true
                }
            } catch (e: Throwable) {
                if (ops.damaged(e)) return Outcome.Damaged(e)
                log("telemetry.db not opened", e)
                failedAt = clock()
                return Outcome.Unavailable
            }
        }
        return try {
            // A file nobody reconciled yet: the process that made it died first, or it is the very first file.
            if (opened && !current.store.reconciled()) newFile()
            Outcome.Done(block(current.store))
        } catch (e: Throwable) {
            // The corruption flag counts even when the SQLite error was hidden by a later one (a failed endTransaction).
            if (current.takeCorruption() || ops.damaged(e)) {
                // Drop the handle before anything else: its transaction has ended, so this process holds no SQLite lock.
                // The shared lock is held and the generation was just checked: closing it is safe (see closeHandle).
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
        retireHandle()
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
                        // The process that made it may have died before it set the flag.
                        if (!fresh.store.reconciled()) newFile()
                        return@exclusive true
                    }
                    runCatching { fresh.close() }
                }
                // First the generation, then the delete (see the class comment).
                lock.bump()
                ops.delete()
                val created = try {
                    ops.open()
                } catch (e: Throwable) {
                    log("telemetry.db not re-created", e)
                    failedAt = clock()
                    return@exclusive false
                }
                handle = created
                generation = lock.generation()
                log("telemetry.db re-created", null)
                newFile()
                true
            }
        } catch (e: Throwable) {
            log("telemetry.db repair failed", e)
            false
        }
    }

    /** [onNewFile] as a use nested in the current one: it reuses this handle and lock. Never throws. */
    private fun newFile() {
        depth++
        try {
            onNewFile()
        } catch (e: Throwable) {
            log("telemetry reconciliation of a new file failed", e)
        } finally {
            depth--
        }
    }

    /**
     * Drops the current handle without closing it, for a handle whose file may have been replaced (see the class
     * comment): the generation moved, or it is not known under a lock.
     */
    private fun retireHandle() {
        handle?.let { retired += it }
        handle = null
    }

    /**
     * Closes the current handle. Only under the process lock with the generation unchanged: no re-creation happened
     * since it was opened (the bump comes before any delete), so the path still names its file, and whatever SQLite
     * removes on close is its own. A file that keeps failing but is judged healthy must not leak a handle per use.
     */
    private fun closeHandle() {
        handle?.let { runCatching { it.close() } }
        handle = null
    }
}
