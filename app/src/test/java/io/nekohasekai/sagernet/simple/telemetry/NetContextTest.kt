package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The network context of every event (spec «Конверт пакета и события», openapi `NetContext`). */
class NetContextTest {

    private val schemaPattern = Regex("^[0-9]{3}-[0-9]{2,3}$")

    /** Telephony values that fail the test when read: they must not be read for a network that is not cellular. */
    private val untouchable: () -> String? = { throw AssertionError("telephony read for a non-cellular network") }
    private val untouchableRoaming: () -> Boolean = { throw AssertionError("roaming read for a non-cellular network") }

    private fun cellular(operator: String?, sim: String?, roaming: Boolean) =
        NetContext.of(true, wifi = false, cellular = true, ethernet = false, offlineVpn = false, { operator }, { sim }, { roaming })

    @Test
    fun noNetworkIsNone() {
        val context = NetContext.of(false, wifi = true, cellular = true, ethernet = true, offlineVpn = true, untouchable, untouchable, untouchableRoaming)
        assertEquals(NetContext("none"), context)
        assertEquals("""{"type":"none"}""", context.json().toString())
    }

    @Test
    fun wifiEthernetAndOtherCarryNoOperator() {
        assertEquals(NetContext("wifi"), NetContext.of(true, true, false, false, false, untouchable, untouchable, untouchableRoaming))
        assertEquals(NetContext("ethernet"), NetContext.of(true, false, false, true, false, untouchable, untouchable, untouchableRoaming))
        // A VPN alone (Android 7-8 report no underlying transport), Bluetooth, USB: never "vpn".
        assertEquals(NetContext("other"), NetContext.of(true, false, false, false, false, untouchable, untouchable, untouchableRoaming))
    }

    @Test
    fun aVpnWithoutAPhysicalNetworkIsNone() {
        // Crown's tunnel up, the phone offline (Android 9+: the VPN shows no underlying transport): none, not other.
        assertEquals(NetContext("none"), NetContext.of(true, false, false, false, true, untouchable, untouchable, untouchableRoaming))
        // A VPN over Wi-Fi or cellular is that network.
        assertEquals(NetContext("wifi"), NetContext.of(true, true, false, false, true, untouchable, untouchable, untouchableRoaming))
        assertEquals(NetContext("cellular", "250-01"), NetContext.of(true, false, true, false, true, { "25001" }, untouchable, { false }))
    }

    @Test
    fun wifiWinsOverCellularOnOneNetwork() {
        // A carrier Wi-Fi network can carry both transports: it is Wi-Fi, and no MCC-MNC goes with it.
        assertEquals(NetContext("wifi"), NetContext.of(true, true, true, false, false, untouchable, untouchable, untouchableRoaming))
    }

    @Test
    fun cellularAtHomeHasTheNetworkCodeOnly() {
        val context = cellular("25001", "25001", roaming = false)
        assertEquals(NetContext("cellular", "250-01"), context)
        assertFalse(context.json().has("sim_mcc_mnc"))
    }

    @Test
    fun cellularRoamingAddsTheSimCode() {
        val context = cellular("310260", "25099", roaming = true)
        assertEquals(NetContext("cellular", "310-260", "250-99"), context)
        val json = context.json()
        assertEquals("cellular", json.getString("type"))
        assertTrue(schemaPattern.matches(json.getString("mcc_mnc")))
        assertTrue(schemaPattern.matches(json.getString("sim_mcc_mnc")))
    }

    @Test
    fun theSimIsNotReadAtHome() {
        val context = NetContext.of(true, false, true, false, false, { "25001" }, untouchable, { false })
        assertNull(context.simMccMnc)
    }

    @Test
    fun badOperatorValuesAreLeftOut() {
        for (bad in listOf(null, "", "2500", "2500123", "25O01", "250-01", " ", "２５００１")) {
            assertEquals("operator '$bad'", NetContext("cellular"), cellular(bad, bad, roaming = true))
        }
        assertEquals("250-01", NetContext.mccMnc(" 25001 "))
        assertEquals("310-260", NetContext.mccMnc("310260"))
    }

    @Test
    fun theEventEnvelopeCarriesTheNetworkContext() {
        val event = TelemetryEvent(
            "abc", "crash", "ui", 1L, 2L, 3, 4L, JSONObject().put("net", "forged").put("kind", "java"),
            NetContext("cellular", "250-01", "250-99"),
        )
        val net = JSONObject(event.body()).getJSONObject("net")
        assertEquals("cellular", net.getString("type"))
        assertEquals("250-01", net.getString("mcc_mnc"))
        assertEquals("250-99", net.getString("sim_mcc_mnc"))
        assertEquals(3, net.length())
        // The file of a crashing process keeps it, and so does the queue after the move.
        val back = TelemetryEvent.fromFile(event.fileText())!!
        val moved = JSONObject(back.body).getJSONObject("net")
        assertEquals("250-01", moved.getString("mcc_mnc"))
        assertEquals("250-99", moved.getString("sim_mcc_mnc"))
    }

    @Test
    fun anEventWithoutContextGetsItStampedLater() {
        val event = TelemetryEvent("abc", "crash", "ui", 1L, 2L, 3, 4L)
        assertFalse(JSONObject(event.body()).has("net"))
        val stamped = event.withNet(NetContext("wifi"))
        assertEquals("wifi", JSONObject(stamped.body()).getJSONObject("net").getString("type"))
        assertEquals(event.id, stamped.id)
        assertEquals(event.t, stamped.t)
    }

    /** Source checks: no SSID, IP, operator name, or new permission; the queue stamps every path. */
    @Test
    fun theDeviceReaderReadsNothingPrivate() {
        val root = File("src/simple/java/io/nekohasekai/sagernet/simple/telemetry")
        val reader = File(root, "TelemetryNet.kt").readText()
        for (forbidden in listOf("ssid", "SSID", "LinkProperties", "linkProperties", "OperatorName", "operatorName",
            "WifiManager", "WifiInfo", "transportInfo")) {
            assertFalse("TelemetryNet reads $forbidden", reader.contains(forbidden))
        }
        // The VPN transport is only a condition, never a type.
        assertFalse(File(root, "NetContext.kt").readText().contains("\"vpn\""))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("READ_PHONE_STATE"))
        val queue = File(root, "TelemetryQueue.kt").readText()
        assertTrue(queue.contains("TelemetryNet.now()"))
        assertEquals(2, Regex("""event\.withNet\(TelemetryNet\.read\(\)\)""").findAll(queue).count())
    }
}
