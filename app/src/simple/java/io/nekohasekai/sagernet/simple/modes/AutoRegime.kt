package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.ClashModeOverlay
import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.simple.regime.NetworkRegimeWatcher
import io.nekohasekai.sagernet.simple.regime.RegimeHold
import io.nekohasekai.sagernet.simple.regime.RegimeStore
import io.throneproj.mobile.Instance

/**
 * «Авто» follows the network without a core restart (#104). A config built with the managed smart routing profile
 * also carries the whitelist rules, under the clash mode [WHITELIST] ([ClashModeOverlay]); the managed «Авто» selector
 * runs in both, ordinary servers first. `:bg` sets the clash mode the stored state asks for ([wanted]) when a core
 * starts (it starts with the mode its cache file kept from the last run) and when the network check's result, the
 * physical network or the mode changes. A switch resets the connections, so apps reconnect by the new rules; the core
 * and the TUN stay.
 */
object AutoRegime {

    /** The clash mode of the whitelist rules. */
    const val WHITELIST = "whitelist"

    /** sing-box's default clash mode, in which the config routes by its routing profile alone. */
    const val DEFAULT = "Rule"

    /**
     * The whitelist rules beyond the generator's own head rules (DNS hijack): private networks direct, everything
     * else through the proxy, as in the managed whitelist routing profile (TrafficModes.ensureWhitelistRoute).
     */
    fun overlay(name: String): ClashModeOverlay = ClashModeOverlay(
        mode = WHITELIST,
        name = name,
        rules = listOf(jsonObjectOf("ip_is_private" to true, "action" to "route", "outbound" to Tags.DIRECT)),
        final = Tags.PROXY,
    )

    /**
     * The overlay of a config built with routing profile [routeId]: the managed smart profile carries it whatever the
     * mode, so a switch between «Авто» and another mode on that profile needs no rebuild either; null otherwise.
     */
    fun overlayFor(routeId: Long): ClashModeOverlay? = try {
        val smart = TrafficModes.managedIds().smartRoute
        if (smart > 0L && routeId == smart) overlay(app.getString(R.string.simple_route_whitelist_name)) else null
    } catch (e: Exception) {
        Logs.w(e)
        null
    }

    /**
     * The clash mode the stored state asks for: the whitelist rules while «Авто» found whitelists in the physical
     * network the device is in now (a result of another network does not count), the routing profile's own otherwise.
     * The network is the watcher's own (the one its results are accepted for): DefaultNetworkListener, which
     * RegimeStore.currentNetwork follows, may report a change tens of seconds after the check of the new network ended.
     * Right after a network change the watcher holds the result in force ([NetworkRegimeWatcher.rulesHeld]) until the
     * new network has one or the hold runs out: the stored result counts then whatever network it is of.
     */
    fun wanted(): String {
        val held = NetworkRegimeWatcher.rulesHeld()
        val network = if (held) null else NetworkRegimeWatcher.physicalNetwork() ?: RegimeStore.currentNetwork()
        return wanted(TrafficModes.mode(), RegimeHold.whitelistRules(RegimeStore.read(), held, network))
    }

    fun wanted(mode: TrafficMode, whitelistsDetected: Boolean): String =
        if (mode == TrafficMode.AUTO && whitelistsDetected) WHITELIST else DEFAULT

    private val lock = Any()

    /**
     * `:bg`: the running core, if there is one, takes the clash mode [wanted] asks for now. Only a started one: a core
     * still being built (the network check runs while the service connects) reads the stored state in
     * SimpleHooks.onCoreStarted, which comes right after it is attached as running.
     */
    fun sync(reason: String) {
        val box = CoreRuntime.running?.instance ?: return
        try {
            applyTo(box, reason)
        } catch (e: Exception) {
            Logs.w("simple regime: clash mode not set ($reason)", e)
        }
    }

    /**
     * `:bg`: [box] takes the clash mode [wanted] asks for, when its config carries the whitelist rules, and
     * [RegimeStore] says whether «Авто» runs them now (the home screen's mode card).
     */
    fun applyTo(box: Instance, reason: String) = synchronized(lock) {
        val carries = box.clashModeList().let { modes ->
            var found = false
            while (modes.hasNext()) if (modes.next().equals(WHITELIST, ignoreCase = true)) found = true
            found
        }
        val target = if (carries) wanted() else DEFAULT
        if (carries) {
            val current = box.clashMode()
            if (!current.equals(target, ignoreCase = true)) {
                box.setClashMode(target)
                // Connections opened by the other rules close, so the apps reconnect by these.
                box.resetNetwork()
                Logs.i("simple regime: rules of «Авто» $current -> $target ($reason)")
            }
        }
        RegimeStore.setWhitelistRulesRunning(target == WHITELIST)
    }
}
