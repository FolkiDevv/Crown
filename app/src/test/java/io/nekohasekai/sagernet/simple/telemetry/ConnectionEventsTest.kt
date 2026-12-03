package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The connection events from reference inputs (add-proactive-telemetry C4, tasks 10.1, 10.4): a foreign server leaves
 * nothing but `{foreign: true}`, whatever its name, address or error text.
 */
class ConnectionEventsTest {

    private val own = ServerInfo(true, "Own NL-1")
    private val foreign = ServerInfo(false, "Foreign DE 203.0.113.77")
    private val foreignError = "dial tcp 203.0.113.77:8443: connect: connection refused (foreign.example.net)"

    /** No trace of the foreign server anywhere in [json]. */
    private fun assertNoForeign(json: JSONObject) {
        val text = json.toString()
        for (trace in listOf("203.0.113.77", "8443", "Foreign DE", "foreign.example.net", "connection refused")) {
            assertFalse("$trace leaked: $text", trace in text)
        }
    }

    @Test
    fun serverRefOfOwnAndForeign() {
        assertJson("""{"name":"Own NL-1"}""", own.ref())
        assertJson("""{"foreign":true}""", foreign.ref())
        assertEquals("", foreign.name)
        assertEquals(200, ServerInfo(true, "x".repeat(500)).ref().getString("name").length)
    }

    @Test
    fun failedStartOnForeignServerHasKindOnly() {
        val json = ConnectionEvents.connectAttempt(
            connected = false, connectMs = 1200, firstOkMs = null, error = ConnectErrorKind.CORE,
            auto = false, server = foreign, restore = false,
        )
        assertNoForeign(json)
        assertEquals("failed", json.getString("outcome"))
        assertEquals("core", json.getString("error_kind"))
        assertJson("""{"foreign":true}""", json.getJSONObject("server"))
        assertFalse(json.has("error_text"))
        assertFalse(json.has("first_ok_ms"))
    }

    @Test
    fun failedStartOnOwnServerHasKindOnly() {
        // The error text carries hosts, addresses and ports even for an own server: never sent.
        val json = ConnectionEvents.connectAttempt(false, 10, null, ConnectErrorKind.RULE_SET, false, own, false)
        assertJson("""{"outcome":"failed","mode":"manual","server":{"name":"Own NL-1"},"restore":false,"error_kind":"rule_set"}""", json)
    }

    @Test
    fun linksKeepOnlySchemeAndHost() {
        assertEquals(
            "download https://rules.example.org failed",
            TelemetryLinks.hostOnly("download https://u:pw@rules.example.org/private/token-1234.srs?key=abc failed"),
        )
        assertEquals("tls://1.1.1.1:853", TelemetryLinks.hostOnly("tls://1.1.1.1:853/x"))
        assertEquals("8.8.8.8 local", TelemetryLinks.hostOnly("8.8.8.8 local"))
    }

    @Test
    fun autoProbesBetweenPolls() {
        // A dead member with a full failure window: the window counter no longer moves, the probes do.
        assertEquals(0 to 1, ConnectionEvents.newProbes(1, okMoved = false, failMoved = true, streak = 0))
        assertEquals(3 to 0, ConnectionEvents.newProbes(3, okMoved = true, failMoved = false, streak = 9))
        // A failure, then two successes.
        assertEquals(2 to 1, ConnectionEvents.newProbes(3, okMoved = true, failMoved = true, streak = 2))
        assertEquals(1 to 1, ConnectionEvents.newProbes(2, okMoved = true, failMoved = true, streak = 5))
        // A rebuilt core (counter back to 0) or nothing new.
        assertEquals(0 to 0, ConnectionEvents.newProbes(-40, okMoved = true, failMoved = false, streak = 1))
        assertEquals(0 to 0, ConnectionEvents.newProbes(0, okMoved = false, failMoved = false, streak = 1))
    }

    @Test
    fun connectedAttemptHasTimesAndNullFirstOk() {
        val json = ConnectionEvents.connectAttempt(true, 900, null, null, true, own, true)
        assertEquals("connected", json.getString("outcome"))
        assertEquals("auto", json.getString("mode"))
        assertTrue(json.getBoolean("restore"))
        assertEquals(900, json.getLong("connect_ms"))
        assertTrue(json.has("first_ok_ms"))
        assertTrue(json.isNull("first_ok_ms"))
        assertFalse(json.has("error_kind"))
        val ok = ConnectionEvents.connectAttempt(true, 900, 4200, null, false, foreign, false)
        assertEquals(4200, ok.getLong("first_ok_ms"))
        assertNoForeign(ok)
    }

    @Test
    fun firstOkOnlyWithinTheWindow() {
        assertEquals(1500L, ConnectionEvents.firstOk(10_000, 11_500))
        assertNull(ConnectionEvents.firstOk(10_000, 10_000 + 60_001))
        assertNull(ConnectionEvents.firstOk(10_000, null))
        assertNull(ConnectionEvents.firstOk(10_000, 9_000))
    }

    @Test
    fun sessionEndReasons() {
        val json = ConnectionEvents.sessionEnd(3600, SessionEndReason.REVOKED, 2)
        assertJson("""{"duration_s":3600,"reason":"revoked","restarts":2}""", json)
        assertFalse(ConnectionEvents.sessionEnd(5, SessionEndReason.CONSENT_MISSING, null).has("restarts"))
        assertEquals(
            listOf("user", "app", "revoked", "start_failed", "no_profile", "consent_missing", "farewell"),
            SessionEndReason.entries.map { it.key },
        )
        // Only the app's own stop is taken from the stop broadcast; anything else there is the user's Stop.
        assertEquals(SessionEndReason.APP, SessionEndReason.ofStop("app"))
        assertEquals(SessionEndReason.USER, SessionEndReason.ofStop(null))
        assertEquals(SessionEndReason.USER, SessionEndReason.ofStop("farewell"))
    }

    @Test
    fun autoSwitchFromForeignHasNoReasonNorStats() {
        val stats = NodeStats(120, 80, 900, 3, 1)
        val json = ConnectionEvents.autoSwitch(foreign, own, "member failed: $foreignError", stats)
        assertNoForeign(json)
        assertFalse(json.has("reason"))
        assertFalse(json.has("from_stats"))
        assertJson("""{"foreign":true}""", json.getJSONObject("from"))
        val toForeign = ConnectionEvents.autoSwitch(own, foreign, foreignError, stats)
        assertNoForeign(toForeign)
        assertFalse(toForeign.has("reason"))
        assertEquals(120, toForeign.getJSONObject("from_stats").getInt("avg_ms"))
    }

    @Test
    fun autoSwitchBetweenOwnServers() {
        val json = ConnectionEvents.autoSwitch(own, ServerInfo(true, "Own FI-2"), "r".repeat(150), NodeStats(1, 2, 3, 4, 5))
        assertEquals(100, json.getString("reason").length)
        assertJson("""{"avg_ms":1,"min_ms":2,"max_ms":3,"failures":4,"dial_fail":5}""", json.getJSONObject("from_stats"))
    }

    @Test
    fun autoRebuildCountsOnlyWhenExhausted() {
        val exhausted = ConnectionEvents.autoRebuild(AutoRebuildTrigger.EXHAUSTED, Triple(8, 0, 0), false)
        assertJson("""{"trigger":"exhausted","members_probed":8,"alive":0,"qualified":0,"has_network":false}""", exhausted)
        val pin = ConnectionEvents.autoRebuild(AutoRebuildTrigger.PIN, Triple(8, 1, 1), true)
        assertJson("""{"trigger":"pin"}""", pin)
    }

    @Test
    fun regimeChange() {
        assertJson("""{"from":"normal","to":"whitelist"}""", ConnectionEvents.regimeChange("normal", "whitelist"))
    }
}
