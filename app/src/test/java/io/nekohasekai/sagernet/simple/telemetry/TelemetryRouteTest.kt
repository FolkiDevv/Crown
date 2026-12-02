package io.nekohasekai.sagernet.simple.telemetry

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The core rule «backend host → proxy» ahead of the user's rules (add-proactive-telemetry D6, tasks 7.3, 7.4). */
class TelemetryRouteTest {

    @Test
    fun ruleMatchesTheHostByNameOrAddress() {
        assertNull(TelemetryRoute.rule(""))
        assertEquals("""{"action":"route","domain":["t.example.org"],"outbound":"proxy"}""", TelemetryRoute.rule("T.example.org")!!.toCompact())
        assertEquals("""{"action":"route","ip_cidr":["10.0.2.2/32"],"outbound":"proxy"}""", TelemetryRoute.rule("10.0.2.2")!!.toCompact())
        assertEquals("""{"action":"route","ip_cidr":["2001:db8::1/128"],"outbound":"proxy"}""", TelemetryRoute.rule("[2001:db8::1]")!!.toCompact())
    }

    /** A whitelist-like profile: the backend host sent direct by the user's rule, everything else direct too. */
    private fun build(host: String): GeneratedConfig {
        val socks = Socks().apply {
            name = "server"
            server = "203.0.113.10"
            serverPort = 1080
        }
        val profiles = ProfileProvider { id -> if (id == 1L) socks else null }
        val userRule = RouteRule().apply {
            name = "user"
            domain = mutableListOf("t.example.org")
            ip_cidr = mutableListOf("10.0.2.2/32")
            outbound_id = OutboundIds.BLOCK
        }
        val route = RouteProfile().apply {
            name = "whitelist"
            default_outbound_id = OutboundIds.DIRECT
            rules = mutableListOf(userRule)
        }
        val generator = ConfigGenerator(
            profiles,
            // A set DNS timeout: an empty one is checked through an Android string (Validation.duration).
            GeneratorSettings(telemetryHost = host, dnsQueryTimeout = "5s"),
            routing = RoutingInput(route, RuleSetCatalog(emptyList())),
        )
        val config = generator.build(1L)
        assertNull(config.error)
        return config
    }

    private fun rulesOf(config: GeneratedConfig): JSONArray = JSONObject(config.coreConfig).getJSONObject("route").getJSONArray("rules")

    private fun indexOf(rules: JSONArray, predicate: (JSONObject) -> Boolean): Int =
        (0 until rules.length()).firstOrNull { predicate(rules.getJSONObject(it)) } ?: -1

    @Test
    fun backendRuleGoesBeforeTheUserRules() {
        for ((host, key, value) in listOf(
            Triple("t.example.org", "domain", "t.example.org"),
            Triple("10.0.2.2", "ip_cidr", "10.0.2.2/32"),
        )) {
            val config = build(host)
            val rules = rulesOf(config)
            val backend = indexOf(rules) { it.optString("outbound") == "proxy" && it.optJSONArray(key)?.optString(0) == value }
            val user = indexOf(rules) { it.optString("outbound") != "proxy" && it.has("domain") }
            assertTrue("backend rule missing for $host: $rules", backend >= 0)
            assertTrue("user rule missing: $rules", user >= 0)
            assertTrue("backend rule must precede the user rule: $rules", backend < user)
            assertEquals("route", rules.getJSONObject(backend).getString("action"))
            // Each route rule keeps its origin, the backend one named in the route tester.
            assertEquals(rules.length(), config.routeRuleOrigins.size)
            val origin = config.routeRuleOrigins[backend]
            assertEquals(RouteRuleOriginKind.PROFILE_RULE, origin.kind)
            assertEquals(-1, origin.profileRule)
            assertEquals(TelemetryRoute.RULE_NAME, origin.name)
            assertEquals("user", config.routeRuleOrigins[user].name)
            // Sniffing comes first, so a tun connection carries its domain when the rule is checked.
            assertTrue(indexOf(rules) { it.optString("action") == "sniff" } < backend)
        }
    }

    @Test
    fun noRuleWithoutABackendAddress() {
        val config = build("")
        val rules = rulesOf(config)
        assertEquals(-1, indexOf(rules) { it.optString("outbound") == "proxy" })
        assertEquals(rules.length(), config.routeRuleOrigins.size)
        assertTrue(config.routeRuleOrigins.none { it.name == TelemetryRoute.RULE_NAME })
    }
}
