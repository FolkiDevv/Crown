package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject

/** Where a delay of an own server was measured (`server_latency.sources`). Never «Починка», never the regime probes. */
enum class LatencySource(val key: String) {
    /** The running «Авто» core's own probes of its members. */
    AUTO_CORE("auto_core"),

    /** URL tests nobody pressed for: the «Авто» ranking, the test after a subscription update. */
    URL_TEST("url_test"),

    /** The check of the running connection (the home screen's, the stats bar's, a test of the current connection). */
    CURRENT_CONNECTION("current_connection"),

    /** URL tests the user started from a server list. */
    MANUAL("manual"),
}

/** One measurement: [ms] the delay, or -1 for a failure with its [errorKind]. */
class LatencyRow(
    @JvmField val window: Long,
    @JvmField val server: String,
    @JvmField val source: String,
    @JvmField val ms: Int,
    @JvmField val errorKind: String,
)

/**
 * The hourly aggregate of the own servers' delays (spec «Часовой агрегат задержек своих серверов», openapi
 * `ServerLatencyEvent`): the measurements of one hour by the device clock wait in table `latency` of `telemetry.db`
 * and leave as one `server_latency` per server and window once the window is over; an empty window sends nothing.
 */
object ServerLatency {

    const val TYPE = "server_latency"
    const val WINDOW_MS = 60L * 60 * 1000

    /** A bound on the rows of one window (an «Авто» of many members probes often): later ones are dropped. */
    const val MAX_ROWS_PER_WINDOW = 20_000

    @JvmStatic
    fun windowStart(t: Long): Long = t - Math.floorMod(t, WINDOW_MS)

    /**
     * A short kind of a probe's error, never its text (which may hold an address): `timeout`, `dns`, `tls`, `refused`,
     * `reset`, `unreachable` or `other`.
     */
    @JvmStatic
    fun errorKind(error: String?): String {
        val text = error.orEmpty().lowercase()
        return when {
            text.isEmpty() -> "other"
            "timeout" in text || "timed out" in text || "deadline exceeded" in text -> "timeout"
            "no such host" in text || "resolve" in text || "dns" in text || "unknownhost" in text -> "dns"
            "tls" in text || "ssl" in text || "certificate" in text || "handshake" in text || "x509" in text -> "tls"
            "refused" in text -> "refused"
            "reset" in text || "eof" in text || "broken pipe" in text -> "reset"
            "unreachable" in text || "no route" in text -> "unreachable"
            else -> "other"
        }
    }

    /** Nearest-rank percentile [p] (0..100) of ascending [sorted]. */
    @JvmStatic
    fun percentile(sorted: List<Int>, p: Int): Int {
        if (sorted.isEmpty()) return 0
        val rank = Math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /** `LatencyStats` of one source's [rows]. */
    @JvmStatic
    fun stats(rows: List<LatencyRow>): JSONObject {
        val ok = rows.filter { it.ms >= 0 }.map { it.ms }.sorted()
        val failed = rows.filter { it.ms < 0 }
        val json = JSONObject().put("ok", ok.size).put("failed", failed.size)
        if (ok.isNotEmpty()) {
            json.put("p50_ms", percentile(ok, 50)).put("p90_ms", percentile(ok, 90))
                .put("min_ms", ok.first()).put("max_ms", ok.last())
        }
        if (failed.isNotEmpty()) {
            val errors = JSONObject()
            for ((kind, list) in failed.groupBy { it.errorKind.ifEmpty { "other" } }.toSortedMap()) errors.put(kind, list.size)
            json.put("errors", errors)
        }
        return json
    }

    /** The type fields of one server's window: its [rows] by source. */
    @JvmStatic
    fun event(server: String, window: Long, rows: List<LatencyRow>): JSONObject {
        val sources = JSONObject()
        for ((source, list) in rows.groupBy { it.source }.toSortedMap()) sources.put(source, stats(list))
        return JSONObject()
            .put("server", JSONObject().put("name", server.take(ServerInfo.MAX_NAME)))
            .put("window_start", window)
            .put("sources", sources)
    }

    /** The events of every window in [rows], one per (window, server), windows in order. */
    @JvmStatic
    fun events(rows: List<LatencyRow>): List<JSONObject> =
        rows.groupBy { it.window to it.server }.toSortedMap(compareBy({ it.first }, { it.second }))
            .map { (key, list) -> event(key.second, key.first, list) }
}

/**
 * Table `latency` of `telemetry.db` (version 2 of TelemetryStore): the measurements of windows not sent yet. Writes go
 * only from `:bg`, where the measurements are; closing goes from either process (the debug probe runs in the UI).
 */
class LatencyStore(private val sql: TelemetrySql) {

    companion object {
        @JvmField
        val SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS `latency` (`window` INTEGER NOT NULL, `server` TEXT NOT NULL, " +
                "`source` TEXT NOT NULL, `ms` INTEGER NOT NULL, `error` TEXT NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `latency_window` ON `latency` (`window`)",
        )
        const val DROP = "DROP TABLE IF EXISTS `latency`"
    }

    fun create() {
        for (statement in SCHEMA) sql.execute(statement)
    }

    /** Adds [rows] unless their window is full; returns how many were stored. */
    fun add(rows: List<LatencyRow>): Int = sql.transaction {
        var stored = 0
        for (row in rows) {
            val count = sql.query("SELECT COUNT(*) FROM `latency` WHERE `window` = ?", row.window) { it.long(0) }.first()
            if (count >= ServerLatency.MAX_ROWS_PER_WINDOW) continue
            stored += sql.execute(
                "INSERT INTO `latency` (`window`, `server`, `source`, `ms`, `error`) VALUES (?, ?, ?, ?, ?)",
                row.window, row.server, row.source, row.ms, row.errorKind,
            )
        }
        stored
    }

    /** The rows of the windows that start before [before]. */
    fun before(before: Long): List<LatencyRow> = sql.query(
        "SELECT `window`, `server`, `source`, `ms`, `error` FROM `latency` WHERE `window` < ? ORDER BY `window`", before,
    ) { LatencyRow(it.long(0), it.string(1).orEmpty(), it.string(2).orEmpty(), it.long(3).toInt(), it.string(4).orEmpty()) }

    fun deleteBefore(before: Long): Int = sql.execute("DELETE FROM `latency` WHERE `window` < ?", before)

    /**
     * Closes every window that starts before [before]: in one transaction, each (window, server) becomes one event
     * through [queue] and the rows go. Returns the events made.
     */
    fun close(before: Long, queue: (JSONObject) -> Unit): Int = sql.transaction {
        val events = ServerLatency.events(before(before))
        for (fields in events) queue(fields)
        deleteBefore(before)
        events.size
    }
}
