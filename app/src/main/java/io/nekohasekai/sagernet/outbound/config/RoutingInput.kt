package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.simple.modes.ServicePreset
import io.nekohasekai.sagernet.simple.modes.Direction
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RuleSetCatalog

/**
 * What a started config reads besides the settings and the outbounds (calculatePrerequisites, buildRouteSection,
 * buildAutoSelectorGroup): the route profile named by current_route_id (null when it does not exist), the srslist.h
 * names that rule_set entries may use, the tracked groups of auto-selectors and, where the core is loaded, the
 * core's verdict on auto-selector members. Test configs never read any of them (generate.cpp BuildTestConfig).
 */
class RoutingInput @JvmOverloads constructor(
    @JvmField val profile: RouteProfile?,
    @JvmField val catalog: RuleSetCatalog,
    @JvmField val selectors: SelectorStore = SelectorStore.NONE,
    /** Null skips the core check: members are then checked structurally only. */
    @JvmField val memberCheck: MemberCheck? = null,
    /** Crown: rules of a second clash mode the config carries next to [profile]'s own ([ClashModeOverlay]). */
    @JvmField val overlay: ClashModeOverlay? = null,
    val services: Map<ServicePreset, Direction> = emptyMap(),
) {
    // Never broaden a rule if the catalog lacks one of its exclusions.
    val serviceRules = if (overlay == null) emptyMap() else services.mapNotNull { (service, direction) ->
        direction.outbound?.takeIf { service.available(catalog) }?.let { service to it }
    }.toMap()

    companion object {
        /** The built-in Default profile (RouteProfile::GetDefaultChain) and no rule-set names. */
        @JvmField
        val DEFAULT = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList()))
    }
}

/**
 * IsValid's core half (generate.cpp:2466-2525) for the members an auto-selector is about to build
 * (invalidProfileIDs, :1602-1620): one member the core rejects would fail the whole start, so it is dropped.
 */
fun interface MemberCheck {
    /** The rejected member ids with the core's message; [members] already passed the structural check. */
    fun rejected(members: List<Pair<Long, Outbound>>, ctx: BuildContext): Map<Long, String>

    /**
     * Crown (#125): [rejected] with the members' builds of the structural check (Build / BuildXray under [ctx], by
     * member id), so a member is not built again for the core; a member missing from [built] is built as before.
     */
    fun rejected(members: List<Pair<Long, Outbound>>, ctx: BuildContext, built: Map<Long, BuildResult>): Map<Long, String> =
        rejected(members, ctx)
}
