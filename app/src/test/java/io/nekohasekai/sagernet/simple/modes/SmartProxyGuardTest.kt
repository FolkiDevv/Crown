package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.RouteRuleOriginKind
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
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

/** Keeps YouTube/Google geosite rule-sets on `proxy` ahead of `geoip-ru => direct` in the managed smart profile. */
class SmartProxyGuardTest {

    private val catalog = RuleSetCatalog(
        listOf(
            "geoip-ru" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geoip/ru.srs",
            "geosite-ru" to "https://raw.githubusercontent.com/hiddify/hiddify-geo/rule-set/country/geosite-ru.srs",
            "geosite-category-ru" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/category-ru.srs",
            "geosite-ru-available-only-inside" to "https://raw.githubusercontent.com/runetfreedom/russia-v2ray-rules-dat/release/sing-box/rule-set-geosite/geosite-ru-available-only-inside.srs",
            "geosite-youtube" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/youtube.srs",
            "geosite-google" to "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/google.srs",
        )
    )

    private fun buildBypassRussia(
        withOverlay: Boolean,
        services: Map<ServicePreset, Direction> = emptyMap(),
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
    fun detectsDirectGeoIpRuRuleInArrayOrStringForm() {
        assertTrue(
            SmartProxyGuard.isDirectGeoIpRuRule(
                jsonObjectOf("action" to "route", "outbound" to "direct", "rule_set" to JsonArray.of("geoip-ru", "geosite-ru"))
            )
        )
        assertTrue(
            SmartProxyGuard.isDirectGeoIpRuRule(
                jsonObjectOf("action" to "route", "outbound" to "direct", "rule_set" to "geoip-ru")
            )
        )
        assertFalse(
            SmartProxyGuard.isDirectGeoIpRuRule(
                jsonObjectOf("action" to "route", "outbound" to "proxy", "rule_set" to JsonArray.of("geoip-ru"))
            )
        )
        assertFalse(
            SmartProxyGuard.isDirectGeoIpRuRule(
                jsonObjectOf("action" to "route", "outbound" to "direct", "invert" to true, "rule_set" to JsonArray.of("geoip-ru"))
            )
        )
        assertFalse(
            SmartProxyGuard.isDirectGeoIpRuRule(
                jsonObjectOf("action" to "route", "outbound" to "direct", "rule_set" to JsonArray.of("geosite-ru"))
            )
        )
    }

    @Test
    fun managedSmartProfileRoutesGeositeYouTubeAndGoogleToProxyAheadOfGeoIpRuDirect() {
        val config = buildBypassRussia(withOverlay = true)
        val rules = routeRules(config)
        val guardIdx = rules.indexOfFirst { rule ->
            !rule.has("clash_mode") &&
                rule.optString("action") == "route" &&
                rule.optString("outbound") == "proxy" &&
                rule.optJSONArray("rule_set")?.let { arr ->
                    (0 until arr.length()).any { arr.getString(it) == "geosite-youtube" }
                } == true
        }
        val geoIpRuIdx = rules.indexOfFirst { rule ->
            rule.optString("outbound") == "direct" &&
                rule.optJSONArray("rule_set")?.let { arr ->
                    (0 until arr.length()).any { arr.getString(it) == "geoip-ru" }
                } == true
        }
        val privateIdx = rules.indexOfFirst { !it.has("clash_mode") && it.optBoolean("ip_is_private") }
        val sniffIdx = rules.indexOfFirst { it.optString("action") == "sniff" }
        val overlayLastIdx = rules.indexOfLast { it.has("clash_mode") }

        assertTrue("geosite proxy guard missing: $rules", guardIdx >= 0)
        assertTrue("geoip-ru direct rule missing: $rules", geoIpRuIdx >= 0)
        assertTrue("sniff must come before guard: $rules", sniffIdx < guardIdx)
        assertTrue("whitelist overlay must come before guard: $rules", overlayLastIdx < guardIdx)
        assertTrue("private direct rule stays ahead of guard: $rules", privateIdx < guardIdx)
        assertEquals("guard must sit immediately before geoip-ru => direct: $rules", geoIpRuIdx - 1, guardIdx)
        assertFalse("guard must use geosite rule_set, not hardcoded domain_suffix", rules[guardIdx].has("domain_suffix"))

        val guardTags = rules[guardIdx].getJSONArray("rule_set").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }
        assertEquals(listOf("geosite-youtube", "geosite-google"), guardTags)

        val ruleSetsByTag = routeRuleSets(config).associateBy { it.getString("tag") }
        for (tag in SmartProxyGuard.RULE_SETS) {
            val rs = ruleSetsByTag[tag]
            assertTrue("rule_set definition missing for $tag", rs != null)
            assertEquals("remote", rs!!.getString("type"))
            assertEquals("binary", rs.getString("format"))
            assertTrue("url should use configured mirror: ${rs.getString("url")}", rs.getString("url").startsWith("https://testingcf.jsdelivr.net/gh/"))
        }

        assertEquals(rules.size, config.routeRuleOrigins.size)
        assertEquals(RouteRuleOriginKind.PROFILE_RULE, config.routeRuleOrigins[guardIdx].kind)
        assertEquals(-1, config.routeRuleOrigins[guardIdx].profileRule)
        assertEquals(SmartProxyGuard.RULE_NAME, config.routeRuleOrigins[guardIdx].name)
        assertEquals("ru", config.routeRuleOrigins[geoIpRuIdx].name)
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
            settings = GeneratorSettings(dnsQueryTimeout = "5s", deferRuleSets = true),
            extraRules = listOf(existingYoutube),
        )
        val sets = routeRuleSets(config)
        assertEquals(1, sets.count { it.getString("tag") == "geosite-youtube" })
        assertEquals(1, sets.count { it.getString("tag") == "geosite-google" })
        for (tag in SmartProxyGuard.RULE_SETS) {
            val rs = sets.first { it.getString("tag") == tag }
            assertEquals(ConfigGenerator.EMPTY_RULE_SET_PATH, rs.getString("initial_path"))
            assertEquals("proxy", rs.getJSONObject("http_client").getString("detour"))
        }
    }

    @Test
    fun missingGuardSetsInCatalogAreSkippedGracefully() {
        val minimalCatalog = RuleSetCatalog(
            listOf(
                "geoip-ru" to "https://example.invalid/geoip-ru.srs",
                "geosite-ru" to "https://example.invalid/geosite-ru.srs",
                "geosite-category-ru" to "https://example.invalid/geosite-category-ru.srs",
                "geosite-ru-available-only-inside" to "https://example.invalid/geosite-ru-inside.srs",
            )
        )
        val config = buildBypassRussia(withOverlay = true, ruleSetCatalog = minimalCatalog)
        assertTrue(config.routeRuleOrigins.none { it.name == SmartProxyGuard.RULE_NAME })
        assertEquals(routeRules(config).size, config.routeRuleOrigins.size)
    }

    @Test
    fun classicProfileWithoutOverlayIsNotModified() {
        val config = buildBypassRussia(withOverlay = false)
        val rules = routeRules(config)
        assertTrue(config.routeRuleOrigins.none { it.name == SmartProxyGuard.RULE_NAME })
        assertEquals(rules.size, config.routeRuleOrigins.size)
        val tags = routeRuleSets(config).map { it.getString("tag") }.toSet()
        assertFalse(tags.contains("geosite-youtube"))
        assertFalse(tags.contains("geosite-google"))
    }
}
