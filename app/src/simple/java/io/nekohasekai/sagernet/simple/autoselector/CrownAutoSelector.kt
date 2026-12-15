package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.AutoSelector

/**
 * The config of the selectors Crown builds («Авто», «Авто · белые списки», the country) on the core's own type
 * `crown-auto-selector` (ADR 0013 of FolkiDevv/CrownDesktop, Crown#153; ConfigGenerator, touch point 39). The core's
 * model makes the checks, their intervals and timeouts, the watch of the apps' traffic and the network input itself,
 * so none of the numbers of `auto-selector` go in: the desktop's crownauto.FromAutoSelector drops them the same way.
 * The type rejects options it does not know, so only its own are written.
 */
object CrownAutoSelector {

    const val TYPE = "crown-auto-selector"

    /**
     * [members] in the order the build ranked them; [tiers] the members of each tier of the priority strategy (the
     * members no tier lists form one more tier after the last), null for the latency strategy; [warm] the last results
     * of this network; [restoreSelected] false when results of another network were dropped, so the cache file's
     * last pick (of that network, and a positional tag) is not the first one either; [pinned] empty when none.
     */
    fun group(
        tag: String,
        members: JsonArray,
        url: String,
        toleranceMs: Int,
        tiers: List<JsonArray>?,
        warm: JsonArray,
        restoreSelected: Boolean,
        pinned: String,
    ): JsonObject {
        val group = jsonObjectOf(
            "type" to TYPE,
            "tag" to tag,
            "outbounds" to members,
        )
        if (url.isNotEmpty()) group["url"] = url
        // The type keeps it in an unsigned 16-bit field.
        if (toleranceMs > 0) group["tolerance"] = minOf(toleranceMs, 0xFFFF)
        if (tiers != null) {
            group["strategy"] = AutoSelector.STRATEGY_PRIORITY
            group["tiers"] = JsonArray().also { all -> tiers.forEach { all.add(it) } }
        }
        if (warm.isNotEmpty()) group["warm"] = warm
        if (!restoreSelected) group["restore_selected"] = false
        if (pinned.isNotEmpty()) group["pinned"] = pinned
        return group
    }
}
