package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import java.io.File
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleSetCatalog
import io.nekohasekai.sagernet.route.RuleSets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceRoutingTest {

    private val defaults = ServicePreset.parse(File("src/simple/assets/simple/services.json").readText())
        .associateWith { it.direction(null) }

    private val catalog = RuleSetCatalog(
        listOf(
            "geoip-ru" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geoip/ru.srs",
            "geosite-ru" to "https://raw.githubusercontent.com/hiddify/hiddify-geo/rule-set/country/geosite-ru.srs",
            "geosite-category-ru" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/category-ru.srs",
            "geosite-ru-available-only-inside" to "https://raw.githubusercontent.com/runetfreedom/russia-v2ray-rules-dat/release/sing-box/rule-set-geosite/geosite-ru-available-only-inside.srs",
            "geosite-youtube" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/youtube.srs",
            "geosite-google-gemini" to "https://example.org/google-gemini.srs",
            "geosite-google" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/google.srs",
        )
    )

    private fun buildBypassRussia(
        withOverlay: Boolean,
        services: Map<ServicePreset, Direction> = defaults,
        ruleSetCatalog: RuleSetCatalog = catalog,
        settings: GeneratorSettings = GeneratorSettings(dnsQueryTimeout = "5s", rulesetMirror = RuleSets.MIRROR_CLOUDFLARE),
        extraRules: List<RouteRule> = emptyList(),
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
                    name = "dns"
                    action = "hijack-dns"
                    protocol = "dns"
                },
                RouteRule().apply {
                    name = "private"
                    ip_is_private = true
                    outbound_id = OutboundIds.DIRECT
                },
                *extraRules.toTypedArray(),
                RouteRule().apply {
                    name = "ru"
                    rule_set = mutableListOf(
                        "geoip-ru",
                        "geosite-ru",
                        "geosite-category-ru",
                        "geosite-ru-available-only-inside",
                    )
                    outbound_id = OutboundIds.DIRECT
                },
            )
        }
        val config = ConfigGenerator(
            profiles,
            settings,
            routing = RoutingInput(
                route,
                ruleSetCatalog,
                services = services,
                overlay = if (withOverlay) AutoRegime.overlay("Белые списки") else null,
            ),
        ).build(1L)
        assertNull(config.error)
        return config
    }

    private fun routeRules(config: GeneratedConfig): List<JSONObject> {
        val array: JSONArray = JSONObject(config.coreConfig).getJSONObject("route").getJSONArray("rules")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun routeRuleSets(config: GeneratedConfig): List<JSONObject> {
        val array: JSONArray = JSONObject(config.coreConfig).getJSONObject("route").getJSONArray("rule_set")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    @Test
    fun presetsFollowWhitelistOverlayAndLeaveClassicAlone() {
        val services = mapOf(ServicePreset("Steam", "geosite-steam") to Direction.DIRECT, ServicePreset("Xbox", "geosite-xbox") to Direction.VPN,
            ServicePreset("Epic Games", "geosite-epicgames") to Direction.DEFAULT)
        val tags = listOf("geoip-ru", "geosite-ru", "geosite-category-ru", "geosite-ru-available-only-inside") +
            services.keys.map { it.tag }
        val catalog = RuleSetCatalog(tags.map { it to "https://example.org/$it.srs" })
        fun config(smart: Boolean) = buildBypassRussia(smart, services, catalog)
        val generated = config(true)
        val rules = routeRules(generated)
        val steam = rules.indexOfFirst { it.optString("rule_set") == "geosite-steam" }
        assertTrue(steam > rules.indexOfLast { it.has("clash_mode") })
        assertEquals("direct", rules[steam].getString("outbound"))
        assertEquals("proxy", rules[steam + 1].getString("outbound"))
        assertEquals("Steam", generated.routeRuleOrigins[steam].name)
        val dns = JSONObject(generated.coreConfig).getJSONObject("dns").getJSONArray("rules")
        val dnsRules = (0 until dns.length()).map { dns.getJSONObject(it) }
        assertTrue(dnsRules.any { it.optString("rule_set") == "geosite-xbox" && it.optString("server").startsWith("dns-remote") })
        assertTrue(dnsRules.any { it.optString("rule_set") == "geosite-steam" && it.optString("server").startsWith("dns-direct") })
        assertFalse(rules.any { it.optString("rule_set") == "geosite-epicgames" })
        assertTrue(routeRuleSets(generated).any { it.getString("tag") == "geosite-steam" })
        assertFalse(routeRules(config(false)).any { it.optString("rule_set") == "geosite-steam" })
    }

    @Test
    fun togglingAdBlockPreservesTheOrderOfOtherRules() {
        val off = buildBypassRussia(true)
        val on = buildBypassRussia(true, settings = GeneratorSettings(dnsQueryTimeout = "5s", adblockEnable = true))
        assertFalse(routeRuleSets(off).any { it.getString("tag") == RuleSets.ADBLOCK_TAG })
        assertTrue(routeRuleSets(on).any { it.getString("tag") == RuleSets.ADBLOCK_TAG })
        val withoutAds = routeRules(on).filterNot { it.optJSONArray("rule_set")?.optString(0) == RuleSets.ADBLOCK_TAG }
        assertEquals(routeRules(off).map { it.toString() }, withoutAds.map { it.toString() })
    }

    @Test
    fun adBlockRejectPrecedesServiceRoutes() {
        val config = buildBypassRussia(true, settings = GeneratorSettings(dnsQueryTimeout = "5s", adblockEnable = true))
        val rules = routeRules(config)
        assertEquals(rules.size, config.routeRuleOrigins.size)
        val reject = rules.indexOfFirst { it.optJSONArray("rule_set")?.optString(0) == RuleSets.ADBLOCK_TAG }
        assertTrue(reject >= 0)
        assertEquals("reject", rules[reject].getString("action"))
        for (name in listOf("Google", "YouTube")) {
            assertTrue(config.routeRuleOrigins.indexOfFirst { it.name == name } > reject)
        }
    }

    @Test
    fun googleExcludesBothIndependentServicesInTrafficAndDns() {
        val google = defaults.keys.single { it.title == "Google" }
        val youtube = defaults.keys.single { it.title == "YouTube" }
        val gemini = defaults.keys.single { it.title == "Gemini" }
        assertEquals(Direction.VPN, defaults[google])
        assertEquals(Direction.VPN, defaults[youtube])
        assertEquals(Direction.DEFAULT, defaults[gemini])
        assertEquals(Direction.DEFAULT, google.direction("DEFAULT"))
        val config = buildBypassRussia(true, mapOf(google to Direction.DIRECT, youtube to Direction.VPN))
        val rules = routeRules(config)
        val index = config.routeRuleOrigins.indexOfFirst { it.name == "Google" }
        assertTrue(index > rules.indexOfLast { it.has("clash_mode") })
        assertTrue(index < config.routeRuleOrigins.indexOfFirst { it.name == "ru" })
        assertEquals("direct", rules[index].getString("outbound"))
        assertEquals("proxy", rules[index + 1].getString("outbound"))
        val dns = JSONObject(config.coreConfig).getJSONObject("dns").getJSONArray("rules")
        val googleDns = (0 until dns.length()).map { dns.getJSONObject(it) }
            .first { it.optString("type") == "logical" && it.optString("server").startsWith("dns-direct") }
        for (rule in listOf(rules[index], googleDns)) {
            assertEquals("and", rule.getString("mode"))
            val parts = rule.getJSONArray("rules")
            assertEquals(google.tag, parts.getJSONObject(0).getString("rule_set"))
            val exception = parts.getJSONObject(1)
            assertTrue(exception.getBoolean("invert"))
            assertEquals(listOf(youtube.tag, gemini.tag), exception.getJSONArray("rule_set").let { tags ->
                (0 until tags.length()).map { tags.getString(it) }
            })
        }
        assertTrue(routeRuleSets(config).any { it.getString("tag") == gemini.tag })
        assertEquals(rules.size, config.routeRuleOrigins.size)
    }

    @Test
    fun ipv6GuardCombinesAaaaWithTheWholeLogicalMatch() {
        val config = buildBypassRussia(true, settings = GeneratorSettings(dnsQueryTimeout = "5s", remoteDnsDisableIpv6 = true))
        val rules = JSONObject(config.coreConfig).getJSONObject("dns").getJSONArray("rules")
        val guard = (0 until rules.length()).map { rules.getJSONObject(it) }
            .first { it.optString("type") == "logical" && it.optString("action") == "predefined" }
        assertFalse(guard.has("query_type"))
        val parts = guard.getJSONArray("rules")
        assertEquals("logical", parts.getJSONObject(0).getString("type"))
        assertEquals("AAAA", parts.getJSONObject(1).getJSONArray("query_type").getString(0))
    }

    @Test
    fun choosingByModeRemovesBothLegacyOverrides() {
        val config = buildBypassRussia(true, defaults.mapValues { Direction.DEFAULT })
        assertFalse(routeRuleSets(config).any { it.getString("tag") in defaults.keys.map { service -> service.tag } })
    }

    @Test
    fun deferredRuleSetsApplyToGuardGeositesAndAvoidDuplicates() {
        val existingYoutube = RouteRule().apply {
            name = "existing-yt"
            rule_set = mutableListOf("geosite-youtube")
            outbound_id = OutboundIds.PROXY
        }
        val config = buildBypassRussia(
            withOverlay = true,
            services = defaults.mapValues { (service, direction) -> if (service.title == "Google") Direction.DIRECT else direction },
            settings = GeneratorSettings(dnsQueryTimeout = "5s", deferRuleSets = true),
            extraRules = listOf(existingYoutube),
        )
        assertFalse(config.routeRuleOrigins.any { it.name == "Google" })
        assertTrue(config.routeRuleOrigins.any { it.name == "YouTube" })
        val sets = routeRuleSets(config)
        assertEquals(1, sets.count { it.getString("tag") == "geosite-youtube" })
        assertEquals(1, sets.count { it.getString("tag") == "geosite-google" })
        for (tag in listOf("geosite-google", "geosite-youtube", "geosite-google-gemini")) {
            val rs = sets.first { it.getString("tag") == tag }
            assertEquals(ConfigGenerator.EMPTY_RULE_SET_PATH, rs.getString("initial_path"))
            assertEquals("proxy", rs.getJSONObject("http_client").getString("detour"))
        }
    }

    @Test
    fun missingGuardSetsInCatalogAreSkippedGracefully() {
        val minimalCatalog = RuleSetCatalog(
            listOf(
                "geosite-google" to "https://example.invalid/google.srs",
                "geoip-ru" to "https://example.invalid/geoip-ru.srs",
                "geosite-ru" to "https://example.invalid/geosite-ru.srs",
                "geosite-category-ru" to "https://example.invalid/geosite-category-ru.srs",
                "geosite-ru-available-only-inside" to "https://example.invalid/geosite-ru-inside.srs",
            )
        )
        val config = buildBypassRussia(withOverlay = true, ruleSetCatalog = minimalCatalog)
        assertTrue(config.routeRuleOrigins.none { it.name == "YouTube" || it.name == "Google" })
        assertEquals(routeRules(config).size, config.routeRuleOrigins.size)
    }

    @Test
    fun classicProfileWithoutOverlayIsNotModified() {
        val config = buildBypassRussia(withOverlay = false)
        val rules = routeRules(config)
        assertTrue(config.routeRuleOrigins.none { it.name == "YouTube" || it.name == "Google" })
        assertEquals(rules.size, config.routeRuleOrigins.size)
        val tags = routeRuleSets(config).map { it.getString("tag") }.toSet()
        assertFalse(tags.contains("geosite-youtube"))
        assertFalse(tags.contains("geosite-google"))
    }
}
