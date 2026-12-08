package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.json.JsonObject

/**
 * Crown (#104): the route rules of a second clash mode, carried by one config next to its routing profile's own, so
 * the running core switches between the two with `Instance.setClashMode` instead of a rebuild. While the core runs
 * [mode], [rules] and then a catch-all to [final] decide every connection ahead of the profile's rules, and every DNS
 * query the head rules leave goes to the remote DNS; in any other mode the config routes by its profile alone. The
 * rules may only name the `direct` and `proxy` outbounds. [name] names them in the route tester.
 */
class ClashModeOverlay(
    @JvmField val mode: String,
    @JvmField val name: String,
    @JvmField val rules: List<JsonObject>,
    @JvmField val final: String,
)
