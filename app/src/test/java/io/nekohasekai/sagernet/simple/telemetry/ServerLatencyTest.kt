package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The hourly `server_latency` aggregate (add-proactive-telemetry C4, tasks 10.2, 10.4) on a real SQLite. */
class ServerLatencyTest {

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    private val hour = ServerLatency.WINDOW_MS
    private val t0 = 1_800_000_000_000L - 1_800_000_000_000L % hour

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("latency").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun row(window: Long, server: String, source: LatencySource, ms: Int, error: String = "") =
        LatencyRow(window, server, source.key, ms, error)

    @Test
    fun windowsFollowTheDeviceClockHour() {
        assertEquals(t0, ServerLatency.windowStart(t0))
        assertEquals(t0, ServerLatency.windowStart(t0 + hour - 1))
        assertEquals(t0 + hour, ServerLatency.windowStart(t0 + hour))
    }

    @Test
    fun statsOfOneSource() {
        val rows = listOf(100, 200, 300, 400, 1000).map { row(t0, "A", LatencySource.MANUAL, it) } +
            row(t0, "A", LatencySource.MANUAL, -1, "timeout") + row(t0, "A", LatencySource.MANUAL, -1, "timeout") +
            row(t0, "A", LatencySource.MANUAL, -1, "dns")
        val json = ServerLatency.stats(rows)
        assertEquals(5, json.getInt("ok"))
        assertEquals(3, json.getInt("failed"))
        assertEquals(300, json.getInt("p50_ms"))
        assertEquals(1000, json.getInt("p90_ms"))
        assertEquals(100, json.getInt("min_ms"))
        assertEquals(1000, json.getInt("max_ms"))
        assertJson("""{"dns":1,"timeout":2}""", json.getJSONObject("errors"))
        val failedOnly = ServerLatency.stats(listOf(row(t0, "A", LatencySource.URL_TEST, -1, "tls")))
        assertFalse(failedOnly.has("p50_ms"))
    }

    @Test
    fun errorKindsNeverCarryTheText() {
        val text = "dial tcp 203.0.113.77:8443: i/o timeout"
        assertEquals("timeout", ServerLatency.errorKind(text))
        assertEquals("dns", ServerLatency.errorKind("lookup foreign.example.net: no such host"))
        assertEquals("tls", ServerLatency.errorKind("x509: certificate signed by unknown authority"))
        assertEquals("refused", ServerLatency.errorKind("connect: connection refused"))
        assertEquals("other", ServerLatency.errorKind("weird 203.0.113.77"))
        assertEquals("other", ServerLatency.errorKind(null))
    }

    @Test
    fun oneEventPerServerAndWindowWithSources() {
        // Two own servers measured by «Авто» and a manual URL test in one hour (spec scenario «Окно закрылось»).
        val rows = listOf(
            row(t0, "Own A", LatencySource.AUTO_CORE, 120), row(t0, "Own A", LatencySource.MANUAL, 150),
            row(t0, "Own B", LatencySource.AUTO_CORE, 90), row(t0, "Own B", LatencySource.MANUAL, -1, "timeout"),
        )
        val events = ServerLatency.events(rows)
        assertEquals(2, events.size)
        val a = events[0]
        assertEquals("Own A", a.getJSONObject("server").getString("name"))
        assertEquals(t0, a.getLong("window_start"))
        assertEquals(setOf("auto_core", "manual"), a.getJSONObject("sources").keys().asSequence().toSet())
        assertEquals(1, events[1].getJSONObject("sources").getJSONObject("manual").getInt("failed"))
    }

    @Test
    fun closeSendsOnlyFinishedWindowsAndEmptiesThem() {
        store.latency.add(
            listOf(
                row(t0, "Own A", LatencySource.AUTO_CORE, 120),
                row(t0, "Own B", LatencySource.CURRENT_CONNECTION, 80),
                row(t0 + hour, "Own A", LatencySource.AUTO_CORE, 130),
            )
        )
        val sent = ArrayList<JSONObject>()
        assertEquals(2, store.latency.close(t0 + hour) { sent += it })
        assertEquals(listOf("Own A", "Own B"), sent.map { it.getJSONObject("server").getString("name") })
        assertEquals(1, store.latency.before(Long.MAX_VALUE).size)
        // An empty window sends nothing.
        assertEquals(0, store.latency.close(t0 + hour) { sent += it })
        // The debug probe closes the running window too.
        assertEquals(1, store.latency.close(Long.MAX_VALUE) { sent += it })
        assertTrue(store.latency.before(Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun closeQueuesTheEventsInTheSameTransaction() {
        store.reconcile(own = true, pairs = "[]")
        store.latency.add(listOf(row(t0, "Own A", LatencySource.URL_TEST, 300)))
        store.transaction {
            store.latency.close(t0 + hour) { fields ->
                val body = JSONObject(fields.toString()).put("type", ServerLatency.TYPE).put("id", "e1").toString()
                store.insert(QueuedEvent("e1", 1, t0, 1, 1, body), TelemetryNow(t0 + hour, 2, 1))
            }
        }
        val queued = store.oldest(10)
        assertEquals(1, queued.size)
        assertTrue(queued[0].body.contains("\"server_latency\""))
    }

    @Test
    fun aFileOfVersionOneGetsTheTable() {
        val old = File(dir, "v1.db")
        JdbcSql(old).use { v1 ->
            for (statement in TelemetryStore.SCHEMA) v1.execute(statement)
            val upgraded = TelemetryStore(v1)
            upgraded.upgrade(1)
            upgraded.check()
            upgraded.latency.add(listOf(row(t0, "Own A", LatencySource.MANUAL, 5)))
            assertEquals(1, upgraded.latency.before(Long.MAX_VALUE).size)
        }
        assertEquals(2, TelemetryStore.VERSION)
    }
}
