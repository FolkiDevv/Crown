package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RuleSetCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Any app on the phone can query the local DNS port, so a VPN, whose apps have the tun's DNS server, opens none. */
class DnsListenerTest {

    private fun build(vpnMode: Boolean): JSONObject {
        val server = Socks().apply {
            name = "server"
            server = "203.0.113.1"
            serverPort = 1080
        }
        val config = ConfigGenerator(
            { server },
            GeneratorSettings(vpnMode = vpnMode, dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList())),
        ).build(1L)
        assertNull(config.error)
        return JSONObject(config.coreConfig)
    }

    private fun JSONObject.inboundTags(): List<String> =
        getJSONArray("inbounds").let { all -> (0 until all.length()).map { all.getJSONObject(it).getString("tag") } }

    @Test
    fun aVpnHasNoDnsPort() {
        val config = build(vpnMode = true)
        assertFalse(Tags.DNS_IN in config.inboundTags())
        assertTrue(Tags.TUN_IN in config.inboundTags())
        // The tun's own DNS still goes to the DNS module.
        assertTrue(config.getJSONObject("route").getJSONArray("rules").toString().contains("hijack-dns"))
        assertNull(SettingsRegistry.listenerPort(SettingsRegistry.Listener.DNS_IN) { null })
    }

    @Test
    fun theProxyOnlyModeKeepsIt() {
        assertTrue(Tags.DNS_IN in build(vpnMode = false).inboundTags())
        val proxyOnly = mapOf(Key.SERVICE_MODE to Key.MODE_PROXY)
        assertEquals(5533, SettingsRegistry.listenerPort(SettingsRegistry.Listener.DNS_IN, proxyOnly::get))
    }
}
