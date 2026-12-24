package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RuleSetCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Any app on the phone can reach a port the core listens on, so the api service exists only for the dashboard. */
class DashboardServiceTest {

    private fun build(apiPort: Int): JSONObject {
        val server = Socks().apply {
            name = "server"
            server = "203.0.113.1"
            serverPort = 1080
        }
        val config = ConfigGenerator(
            { server },
            GeneratorSettings(trafficStats = true, apiPort = apiPort, apiSecret = "secret", dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList())),
        ).build(1L)
        assertNull(config.error)
        return JSONObject(config.coreConfig)
    }

    @Test
    fun trafficStatsAloneOpenNoPort() {
        assertFalse(build(SettingsRegistry.CORE_BOX_API_PORT.default).has("services"))
    }

    @Test
    fun theDashboardListensOnLoopbackWithTheSecret() {
        val api = build(9091).getJSONArray("services").getJSONObject(0)
        assertEquals("127.0.0.1", api.getString("listen"))
        assertEquals(9091, api.getInt("listen_port"))
        assertEquals("secret", api.getString("secret"))
    }
}
