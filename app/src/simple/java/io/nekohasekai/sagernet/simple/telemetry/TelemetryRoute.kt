package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf

/**
 * The core route rule «backend host → `proxy`» (design D6, spec «Маршрут отправки»): ConfigGenerator puts it ahead of
 * the route profile's rules, so neither a whitelist mode nor a user rule sends the backend `direct` or `block`.
 */
object TelemetryRoute {

    /** The rule's name in the route tester (a profile rule without a place in the profile). */
    const val RULE_NAME = "Crown telemetry"

    /** The rule for [host] (an IP literal gets `ip_cidr`, a name `domain`); null without a host. */
    @JvmStatic
    fun rule(host: String): JsonObject? {
        val target = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (target.isEmpty()) return null
        val match = when {
            ':' in target -> "ip_cidr" to JsonArray.of("$target/128")
            OwnSubscriptions.isIpLiteral(target) -> "ip_cidr" to JsonArray.of("$target/32")
            else -> "domain" to JsonArray.of(target)
        }
        return jsonObjectOf(match, "action" to "route", "outbound" to Tags.PROXY)
    }
}
