package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject

/**
 * The client state of remote changes in `sager_net.db` (design D5, D7; spec «Привязка к паре и защита от повтора»,
 * «Занятие изменения между процессами», «История «Изменения администратора»»): `last_n` per HWID (with the pair it was
 * last accepted for) and the history. Two tables of Crown outside Room's schema (Room ignores tables it does not know;
 * the in-app restore copies only its own tables), created on first use. Both processes use them: every decision that
 * matters is one write transaction, which SQLite serialises across processes.
 *
 * `last_n` is per HWID across all its pairs (crown-telemetry contract/vectors/README.md step 4): a HWID with nothing
 * stored has 0, so a copy restored on a phone with another HWID starts from 0.
 */
class RemoteChangeStore(private val sql: TelemetrySql) {

    /** A history row: [record] is the JSON the applier keeps (changes, actions and their results, the outcome). */
    class Row(
        @JvmField val id: String,
        @JvmField val n: Long,
        @JvmField val hwid: String,
        @JvmField val receivedAt: Long,
        @JvmField val state: String,
        @JvmField val leaseUntil: Long,
        @JvmField val record: JSONObject,
    ) {
        val pending: Boolean get() = state == PENDING
    }

    class LastN(@JvmField val hwid: String, @JvmField val lastN: Long, @JvmField val sub: String, @JvmField val at: Long)

    fun ensure() {
        sql.execute(
            "CREATE TABLE IF NOT EXISTS `$LAST_N` (`hwid` TEXT PRIMARY KEY NOT NULL, `last_n` INTEGER NOT NULL, " +
                "`sub` TEXT NOT NULL, `at` INTEGER NOT NULL)"
        )
        sql.execute(
            "CREATE TABLE IF NOT EXISTS `$HISTORY` (`id` TEXT PRIMARY KEY NOT NULL, `n` INTEGER NOT NULL, " +
                "`hwid` TEXT NOT NULL, `received_at` INTEGER NOT NULL, `state` TEXT NOT NULL, " +
                "`lease_until` INTEGER NOT NULL, `record` TEXT NOT NULL)"
        )
    }

    fun lastN(hwid: String): Long =
        sql.query("SELECT `last_n` FROM `$LAST_N` WHERE `hwid` = ?", hwid) { it.long(0) }.firstOrNull() ?: 0L

    /**
     * `last_n` of a `/v1/sync` request with [hwids]: the lowest of them, so no change of any of them is skipped (a
     * device whose own subscriptions all share one HWID, the usual case, sends exactly that HWID's value).
     */
    fun lastNFor(hwids: Collection<String>): Long = hwids.distinct().minOfOrNull(::lastN) ?: 0L

    fun known(id: String): Boolean =
        sql.query("SELECT 1 FROM `$HISTORY` WHERE `id` = ?", id) { it.long(0) }.isNotEmpty()

    fun lastNRows(): List<LastN> =
        sql.query("SELECT `hwid`, `last_n`, `sub`, `at` FROM `$LAST_N` ORDER BY `hwid`") {
            LastN(it.string(0).orEmpty(), it.long(1), it.string(2).orEmpty(), it.long(3))
        }

    /**
     * Takes [change] for this process. One transaction: the id is not known and `n` is above `last_n` of its HWID; then
     * [write] stores the settings and returns the history record; then the history row (unique `id`) goes in, `last_n`
     * of the HWID becomes `n`, and the history is kept to [MAX_ROWS] rows and [MAX_AGE_MS]. So the settings are stored
     * with the claim or not at all. False, and nothing written, when the id is known or `n` is not above `last_n` any
     * more (another process took it first). An exception rolls everything back.
     */
    fun claim(change: RemoteChange, now: Long, leaseMs: Long, write: () -> JSONObject): Boolean =
        sql.transaction {
            if (known(change.id)) return@transaction false
            if (change.n <= lastN(change.hwid)) return@transaction false
            // The settings first: the record holds their values before and after, read in this same transaction.
            val record = write()
            sql.execute(
                "INSERT INTO `$HISTORY` (`id`, `n`, `hwid`, `received_at`, `state`, `lease_until`, `record`) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                change.id, change.n, change.hwid, now, PENDING, now + leaseMs, record.toString(),
            )
            sql.execute("DELETE FROM `$LAST_N` WHERE `hwid` = ?", change.hwid)
            sql.execute(
                "INSERT INTO `$LAST_N` (`hwid`, `last_n`, `sub`, `at`) VALUES (?, ?, ?, ?)",
                change.hwid, change.n, change.sub, now,
            )
            prune(now)
            true
        }

    /** Keeps the newest [MAX_ROWS] rows younger than [MAX_AGE_MS]; a pending row is never removed. */
    private fun prune(now: Long) {
        sql.execute("DELETE FROM `$HISTORY` WHERE `received_at` < ? AND `state` <> ?", now - MAX_AGE_MS, PENDING)
        sql.execute(
            "DELETE FROM `$HISTORY` WHERE `state` <> ? AND `id` NOT IN " +
                "(SELECT `id` FROM `$HISTORY` ORDER BY `received_at` DESC, `n` DESC LIMIT $MAX_ROWS)",
            PENDING,
        )
    }

    /** Stores the progress of a claimed change ([state] [PENDING] or [DONE]); [leaseUntil] keeps others off it. */
    fun update(id: String, record: JSONObject, state: String, leaseUntil: Long) {
        sql.execute(
            "UPDATE `$HISTORY` SET `record` = ?, `state` = ?, `lease_until` = ? WHERE `id` = ?",
            record.toString(), state, leaseUntil, id,
        )
    }

    /**
     * Takes over a pending row whose lease ran out (its process died in the middle): one transaction moves the lease, so
     * only one process resumes it. Null when it is not pending or another process holds it.
     */
    fun takeOver(id: String, now: Long, leaseMs: Long): Row? = sql.transaction {
        val row = row(id) ?: return@transaction null
        if (!row.pending || row.leaseUntil > now) return@transaction null
        sql.execute("UPDATE `$HISTORY` SET `lease_until` = ? WHERE `id` = ?", now + leaseMs, id)
        row
    }

    /** Debug builds only (RemoteProbe `remote_resume`): every pending lease runs out now. */
    fun expireLeases() {
        sql.execute("UPDATE `$HISTORY` SET `lease_until` = 0 WHERE `state` = ?", PENDING)
    }

    /** Pending rows whose lease ran out. */
    fun stale(now: Long): List<String> =
        sql.query(
            "SELECT `id` FROM `$HISTORY` WHERE `state` = ? AND `lease_until` <= ? ORDER BY `n`", PENDING, now,
        ) { it.string(0).orEmpty() }

    fun row(id: String): Row? = rows("WHERE `id` = ?", id).firstOrNull()

    /** The history, newest first. */
    fun history(): List<Row> = rows("ORDER BY `received_at` DESC, `n` DESC")

    private fun rows(tail: String, vararg args: Any?): List<Row> =
        sql.query("SELECT `id`, `n`, `hwid`, `received_at`, `state`, `lease_until`, `record` FROM `$HISTORY` $tail", *args) {
            Row(
                it.string(0).orEmpty(), it.long(1), it.string(2).orEmpty(), it.long(3), it.string(4).orEmpty(), it.long(5),
                try {
                    JSONObject(it.string(6).orEmpty())
                } catch (e: Exception) {
                    JSONObject()
                },
            )
        }

    companion object {
        const val LAST_N = "crown_remote_last_n"
        const val HISTORY = "crown_remote_history"
        const val PENDING = "pending"
        const val DONE = "done"

        /** Spec «История «Изменения администратора»»: 100 records, 90 days. */
        const val MAX_ROWS = 100
        const val MAX_AGE_MS = 90L * 24 * 60 * 60 * 1000
    }
}
