package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.route.RuleSetCatalog

/**
 * Keeps YouTube and Google CDN/API traffic on `proxy` ahead of `geoip-ru => direct` in the managed smart routing
 * profile, using upstream `geosite` rule-sets from the bundled `srslist.h` catalog rather than hardcoded domains.
 *
 * When Google geolocates a VPN server's exit IP to Russia (or Android holds cached ISP GGC IPs), `*.googlevideo.com`
 * and Google CDN hosts resolve to Russian ISP GGC IPs inside `geoip-ru`. Without this carve-out, `Bypass Russia`
 * matches `geoip-ru` and sends those streams `direct` into Russian ISP DPI, hanging playback and hiding the stalls
 * from `crown-auto-selector`.
 */
object SmartProxyGuard {

    /** Name shown in the route tester (a synthetic rule without a place in the stored profile). */
    const val RULE_NAME = "YouTube & Google via proxy"

    private const val GEOIP_RU = "geoip-ru"

    /**
     * `srslist.h` geosite rule-sets routed to `proxy` ahead of `geoip-ru => direct`:
     * - `geosite-youtube`: YouTube web/API/media domains (`googlevideo.com`, `youtube.com`, `ytimg.com`, `ggpht.com`, …)
     * - `geosite-google`: Google CDN/GGC domains (`gvt1.com`, `googleapis.com`, …) that also sit on Russian ISP GGC nodes
     */
    val RULE_SETS: List<String> = listOf(
        "geosite-youtube",
        "geosite-google",
    )

    /** True when [rule] is a non-inverted `route` to `direct` matching the `geoip-ru` rule-set. */
    @JvmStatic
    fun isDirectGeoIpRuRule(rule: JsonObject): Boolean {
        if (rule.string("action") != "route" || rule.string("outbound") != Tags.DIRECT) return false
        if (rule.bool("invert")) return false
        if (rule.isString("rule_set")) return rule.string("rule_set").equals(GEOIP_RU, ignoreCase = true)
        return rule.array("rule_set").any { it is String && it.equals(GEOIP_RU, ignoreCase = true) }
    }

    /** Subset of [RULE_SETS] present in [catalog], preserving order. */
    @JvmStatic
    fun resolveRuleSets(catalog: RuleSetCatalog): List<String> = RULE_SETS.filter { catalog.urlOf(it) != null }

    /** The proxy rule inserted immediately before the `geoip-ru => direct` rule of the managed smart profile. */
    @JvmStatic
    fun proxyRule(ruleSets: List<String>): JsonObject = jsonObjectOf(
        "action" to "route",
        "rule_set" to JsonValues.stringArray(ruleSets),
        "outbound" to Tags.PROXY,
    )
}
