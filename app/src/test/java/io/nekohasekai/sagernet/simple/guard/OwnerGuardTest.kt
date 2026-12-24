package io.nekohasekai.sagernet.simple.guard

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.RouteRuleOriginKind
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.outbound.types.WireGuard
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RuleSetCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OwnerGuardTest {

    private val guard = JSONObject(OwnerGuard.rule().toString()).toString()

    private fun socks() = Socks().apply {
        name = "server"
        server = "203.0.113.1"
        serverPort = 1080
    }

    private fun build(
        ownerGuard: Boolean,
        vpnMode: Boolean = true,
        dnsObject: String? = null,
        server: Outbound = socks(),
    ) = ConfigGenerator(
        { server },
        GeneratorSettings(vpnMode = vpnMode, ownerGuard = ownerGuard, dnsQueryTimeout = "5s", dnsObject = dnsObject.orEmpty()),
        BuildContext.DEFAULT.copy(useDnsObject = dnsObject != null),
        routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList())),
    ).build(1L).also { assertNull(it.error) }

    private fun JSONObject.rules(section: String) =
        getJSONObject(section).getJSONArray("rules").let { all -> (0 until all.length()).map { all.getJSONObject(it).toString() } }

    @Test
    fun theFirstRouteAndDnsRuleRefuseAppsOutsideTheVpn() {
        val config = build(ownerGuard = true)
        val core = JSONObject(config.coreConfig)
        assertEquals(guard, core.rules("route").first())
        assertEquals(guard, core.rules("dns").first())
        // The route tester names each rule by its place.
        assertEquals(RouteRuleOriginKind.OUTSIDE_APP, config.routeRuleOrigins.first().kind)
        assertEquals(core.rules("route").size, config.routeRuleOrigins.size)
    }

    @Test
    fun aRawDnsObjectIsGuardedToo() {
        val servers = """"servers":[{"tag":"dns-direct","type":"local"}]"""
        val own = """{"domain":["example.org"],"server":"dns-direct"}"""
        assertEquals(listOf(guard), JSONObject(build(ownerGuard = true, dnsObject = "{$servers}").coreConfig).rules("dns"))
        val rules = JSONObject(build(ownerGuard = true, dnsObject = """{$servers,"rules":[$own]}""").coreConfig).rules("dns")
        assertEquals(listOf(guard, JSONObject(own).toString()), rules)
    }

    @Test
    fun aPingIsAnsweredInTheTunnelWhereTheServerWouldForwardIt() {
        val wireGuard = WireGuard().apply {
            name = "server"
            private_key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
            address = mutableListOf("10.0.0.2/32")
            peer.address = "203.0.113.1"
            peer.port = 51820
            peer.public_key = private_key
        }
        val ping = JSONObject(OwnerGuard.pingRule().toString()).toString()
        assertEquals(listOf(guard, ping), JSONObject(build(ownerGuard = true, server = wireGuard).coreConfig).rules("route").take(2))
        assertFalse(ping in JSONObject(build(ownerGuard = true).coreConfig).rules("route"))
        assertFalse(ping in JSONObject(build(ownerGuard = false, server = wireGuard).coreConfig).rules("route"))
    }

    @Test
    fun noGuardWhereEveryAppIsInOrThereIsNoTunnel() {
        for (config in listOf(build(ownerGuard = false), build(ownerGuard = true, vpnMode = false))) {
            val core = JSONObject(config.coreConfig)
            assertFalse(guard in core.rules("route") + core.rules("dns"))
        }
        assertFalse(OwnerGuard.isNeeded(perAppList = false, profiles = 1, sdk = 34))
        assertTrue(OwnerGuard.isNeeded(perAppList = true, profiles = 1, sdk = 34))
        // A work profile's apps are outside the owner's VPN.
        assertTrue(OwnerGuard.isNeeded(perAppList = false, profiles = 2, sdk = 34))
        // Android 9 has no owner look-up that leaves apps unnamed.
        assertFalse(OwnerGuard.isNeeded(perAppList = true, profiles = 2, sdk = 28))
    }

    @Test
    fun everyKnownOwnerHasAName() {
        assertEquals(listOf("org.example"), OwnerGuard.names(10123, listOf("org.example")))
        assertEquals(listOf("uid:1051"), OwnerGuard.names(1051, emptyList()))
    }

    @Test
    fun theSystemsDnsPassesUntilThisAndroidNamesTheApps() {
        var privateDns = false
        var remembered = 0
        val dns = OwnerGuard.SystemDns(listOf("172.19.0.2"), appsNamed = false, { remembered++ }, { privateDns }, sdk = 30)
        assertTrue(dns.allows(UDP, "172.19.0.2", 53))
        assertFalse(dns.allows(UDP, "8.8.8.8", 53))
        assertFalse(dns.allows(TCP, "172.19.0.2", 443))
        assertFalse(dns.allows(TCP, "8.8.8.8", 853))

        // An app's web request says nothing of how queries are sent; neither does the system's own query.
        dns.onOwner(10123, "203.0.113.5", 443)
        dns.onOwner(0, "172.19.0.2", 53)
        assertTrue(dns.allows(UDP, "172.19.0.2", 53))
        repeat(2) { dns.onOwner(10123, "172.19.0.2", 53) }
        assertFalse(dns.allows(UDP, "172.19.0.2", 53))
        assertEquals(1, remembered)
        // The next tunnel does not wait for an app's query again.
        assertFalse(OwnerGuard.SystemDns(listOf("172.19.0.2"), appsNamed = true, {}, { false }, sdk = 30).allows(UDP, "172.19.0.2", 53))

        privateDns = true
        assertTrue(dns.allows(UDP, "172.19.0.2", 53))
        assertTrue(dns.allows(TCP, "8.8.8.8", 853))
        assertFalse(dns.allows(UDP, "8.8.8.8", 853))
        assertFalse(dns.allows(TCP, "8.8.8.8", 443))
    }

    /** Android 10 sends every system query as its own user; an app named there asked the tunnel's DNS by itself. */
    @Test
    fun anAppsOwnResolverDoesNotCutTheSystemsDnsOnAndroid10() {
        val dns = OwnerGuard.SystemDns(listOf("172.19.0.2"), appsNamed = false, { fail("remembered") }, { false }, sdk = 29)
        dns.onOwner(10123, "172.19.0.2", 53)
        assertTrue(dns.allows(UDP, "172.19.0.2", 53))
        assertFalse(dns.allows(UDP, "8.8.8.8", 53))
        assertFalse(dns.allows(TCP, "8.8.8.8", 853))
    }

    private companion object {
        const val TCP = 6
        const val UDP = 17
    }
}
