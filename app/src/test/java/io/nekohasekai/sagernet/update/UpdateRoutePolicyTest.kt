package io.nekohasekai.sagernet.update

import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdateRoutePolicyTest {
    @Test fun oldAndroidOnlyUsesDefaultNetworkForUnrestrictedStoppedStartup() {
        fun system(
            sdk: Int = 28, stopped: Boolean = true, retry: Boolean = false,
            proxyOnly: Boolean = false, vpn: Boolean = false, physical: Boolean = true,
        ) = UpdateRoutes.useSystem(sdk, stopped, retry, proxyOnly, vpn, physical)

        assertTrue(system(24))
        assertTrue(system(28))
        assertFalse(system(29))
        assertFalse(system(stopped = false))
        assertFalse(system(retry = true))
        assertFalse(system(proxyOnly = true))
        assertFalse(system(vpn = true))
        assertFalse(system(physical = false))
    }

    @Test fun runningConfigChoosesTunnelEvenAfterPreferenceChanges() {
        val mixed = UpdateRoutes.Mixed("127.0.0.1", 8080, null, null)
        val tun = JSONObject("""{"inbounds":[{"type":"tun","tag":"tun-in"}]}""")
        val both = JSONObject("""{"inbounds":[
            {"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":8080},
            {"type":"tun","tag":"tun-in"}]}""")
        assertEquals("vpn", UpdateRoutes.liveTunnel(tun, mixed, true))
        assertEquals("", UpdateRoutes.liveTunnel(tun, mixed, false))
        assertEquals("mixed", UpdateRoutes.liveTunnel(both, mixed, true))
        assertNull(UpdateRoutes.liveTunnel(both, UpdateRoutes.Mixed("127.0.0.1", 8080, "test", "test"), true))
    }

    @Test fun changedListenerOrAuthFailsClosedEvenWithVpn() {
        val config = JSONObject("""{"inbounds":[
            {"type":"mixed","tag":"mixed-in","listen":"::1","listen_port":8080,
             "users":[{"username":"test","password":"fixture"}]}]}""")
        fun path(
            address: String = "::1", port: Int = 8080, name: String? = "test", pass: String? = "fixture",
        ) = UpdateRoutes.liveTunnel(config, UpdateRoutes.Mixed(address, port, name, pass), true)

        assertEquals("mixed", path())
        assertNull(path(port = 8081))
        assertNull(path(address = "127.0.0.1"))
        assertNull(path(name = null, pass = null))
        assertNull(path(name = "changed"))
        assertNull(path(pass = "changed"))
    }

    @Test fun rejectRulesInEitherActiveOrPendingProfileBlockOnlyWhenEnabled() {
        val normal = RouteProfile()
        val restricted = RouteProfile()
        val rule = RouteRule().apply { action = "reject" }
        restricted.rules.add(rule)
        assertFalse(UpdateRoutes.permitsProfiles(normal, restricted))
        assertFalse(UpdateRoutes.permitsProfiles(restricted, normal))
        rule.disabled = true
        assertTrue(UpdateRoutes.permitsProfiles(normal, restricted))
        assertTrue(UpdateRoutes.permitsProfiles(restricted, normal))
        restricted.default_outbound_id = OutboundIds.BLOCK
        assertFalse(UpdateRoutes.permitsProfiles(normal, restricted))
        assertFalse(UpdateRoutes.permitsProfiles(restricted, normal))
    }
}
