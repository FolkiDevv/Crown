package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.RouteRuleOriginKind
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleSetCatalog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The config «Авто» runs carries the rules of both regimes, the whitelist ones under their clash mode (#104). */
class AutoRegimeConfigTest {

    private val name = "Белые списки"

    /** A smart-like profile: private networks and one site direct, everything else through the proxy. */
    private fun build(
        withOverlay: Boolean,
        settings: GeneratorSettings = GeneratorSettings(dnsQueryTimeout = "5s"),
        context: BuildContext = BuildContext.DEFAULT,
    ): GeneratedConfig {
        val socks = Socks().apply {
            name = "server"
            server = "203.0.113.10"
            serverPort = 1080
        }
        val profiles = ProfileProvider { id -> if (id == 1L) socks else null }
        val route = RouteProfile().apply {
            name = "Bypass Russia"
            default_outbound_id = OutboundIds.PROXY
            rules = mutableListOf(
                RouteRule().apply {
                    name = "private"
                    ip_is_private = true
                    outbound_id = OutboundIds.DIRECT
                },
                RouteRule().apply {
                    name = "ru"
                    domain_suffix = mutableListOf("ru")
                    outbound_id = OutboundIds.DIRECT
                },
            )
        }
        val generator = ConfigGenerator(
            profiles,
            // A set DNS timeout: an empty one is checked through an Android string (Validation.duration).
            settings,
            context,
            routing = RoutingInput(
                route, RuleSetCatalog(emptyList()), overlay = if (withOverlay) AutoRegime.overlay(name) else null,
            ),
        )
        val config = generator.build(1L)
        assertNull(config.error)
        return config
    }

    private fun section(config: GeneratedConfig, key: String): JSONArray =
        JSONObject(config.coreConfig).getJSONObject(key).getJSONArray("rules")

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    @Test
    fun whitelistRulesComeFirstUnderTheirClashMode() {
        val config = build(withOverlay = true)
        val rules = section(config, "route").objects()
        val tagged = rules.withIndex().filter { it.value.has("clash_mode") }
        assertEquals("private networks direct, then the catch-all: $rules", 2, tagged.size)
        assertTrue(tagged.all { it.value.getString("clash_mode") == AutoRegime.WHITELIST })
        val (privateDirect, catchAll) = tagged.map { it.value }
        assertTrue(privateDirect.getBoolean("ip_is_private"))
        assertEquals("direct", privateDirect.getString("outbound"))
        assertEquals(setOf("clash_mode", "action", "outbound"), catchAll.keys().asSequence().toSet())
        assertEquals("proxy", catchAll.getString("outbound"))
        // Only `direct` and `proxy`: never an auto-selector, which a routing rule may not name.
        assertTrue(tagged.all { it.value.getString("outbound") in setOf("direct", "proxy") })
        // Behind sniffing and the DNS hijack, ahead of every rule of the smart profile.
        val first = tagged.first().index
        assertTrue(rules.indexOfFirst { it.optString("action") == "sniff" } < first)
        assertTrue(rules.indexOfFirst { it.optString("action") == "hijack-dns" } < first)
        val ru = rules.indexOfFirst { it.optJSONArray("domain_suffix")?.optString(0) == "ru" }
        assertTrue("the smart profile's rule: $rules", ru > tagged.last().index)
        assertFalse(rules[ru].has("clash_mode"))
        // Each rule keeps its origin; the whitelist ones are named in the route tester.
        assertEquals(rules.size, config.routeRuleOrigins.size)
        for ((index, _) in tagged) {
            assertEquals(RouteRuleOriginKind.PROFILE_RULE, config.routeRuleOrigins[index].kind)
            assertEquals(name, config.routeRuleOrigins[index].name)
        }
        assertEquals("ru", config.routeRuleOrigins[ru].name)
    }

    @Test
    fun whitelistDnsGoesThroughTheTunnel() {
        val dns = section(build(withOverlay = true), "dns").objects()
        val tagged = dns.withIndex().filter { it.value.has("clash_mode") }
        assertEquals("$dns", 1, tagged.size)
        val (index, rule) = tagged.single()
        assertEquals(AutoRegime.WHITELIST, rule.getString("clash_mode"))
        assertEquals("route", rule.getString("action"))
        assertEquals("dns-remote", rule.getString("server"))
        // Ahead of the smart profile's direct sites, which then reach the direct DNS only outside the whitelists.
        val direct = dns.indexOfFirst { it.optString("server") == "dns-direct" && it.has("domain_suffix") }
        assertTrue("$dns", direct > index)
    }

    private fun serverResolver(config: GeneratedConfig): JSONObject =
        JSONObject(config.coreConfig).getJSONObject("route").getJSONObject("default_domain_resolver")

    private fun dnsServer(config: GeneratedConfig, tag: String): JSONObject =
        JSONObject(config.coreConfig).getJSONObject("dns").getJSONArray("servers").objects().single { it.getString("tag") == tag }

    /** #109: a direct DNS the whitelists close must not cut the way to the whitelist servers given by hostname. */
    @Test
    fun serverHostnamesResolveThroughTheNetworksOwnDns() {
        val config = build(withOverlay = true, GeneratorSettings(dnsQueryTimeout = "5s", directDns = "udp://192.0.2.53"))
        val resolver = serverResolver(config)
        assertEquals("dns-local", resolver.getString("server"))
        assertEquals("local", dnsServer(config, "dns-local").getString("type"))
        // The direct DNS still serves the direct sites, and direct connections to a hostname.
        assertEquals("192.0.2.53", dnsServer(config, "dns-direct").getString("server"))
        val direct = JSONObject(config.coreConfig).getJSONArray("outbounds").objects().single { it.getString("tag") == "direct" }
        assertEquals("dns-direct", direct.getJSONObject("domain_resolver").getString("server"))
    }

    @Test
    fun serverHostnameResolverKeepsTheDirectStrategy() {
        val settings = GeneratorSettings(dnsQueryTimeout = "5s", directDns = "udp://192.0.2.53")
        val context = BuildContext.DEFAULT.copy(directDnsDisableIpv6 = true)
        assertEquals("ipv4_only", serverResolver(build(withOverlay = true, settings, context)).getString("strategy"))
    }

    @Test
    fun withoutOverlayServerHostnamesResolveThroughTheDirectDns() {
        val config = build(withOverlay = false, GeneratorSettings(dnsQueryTimeout = "5s", directDns = "udp://192.0.2.53"))
        assertEquals("dns-direct", serverResolver(config).getString("server"))
        val direct = JSONObject(config.coreConfig).getJSONArray("outbounds").objects().single { it.getString("tag") == "direct" }
        assertFalse(direct.has("domain_resolver"))
    }

    @Test
    fun aRawDnsObjectKeepsTheDirectResolver() {
        // A raw DNS object replaces the whole section, dns-local included, so the resolver must not name it.
        val settings = GeneratorSettings(dnsQueryTimeout = "5s", dnsObject = """{"servers":[{"tag":"dns-direct","type":"local"}]}""")
        val config = build(withOverlay = true, settings, BuildContext.DEFAULT.copy(useDnsObject = true))
        assertEquals("dns-direct", serverResolver(config).getString("server"))
    }

    @Test
    fun noOverlayNoClashMode() {
        val config = build(withOverlay = false)
        assertFalse(config.coreConfig.contains("clash_mode"))
        assertEquals(section(config, "route").length(), config.routeRuleOrigins.size)
    }
}
