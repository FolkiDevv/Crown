package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorProfiles
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlan
import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlanner
import io.nekohasekai.sagernet.simple.regime.NetworkRegimeWatcher
import io.nekohasekai.sagernet.simple.regime.Regime

/**
 * Crown (touch point 33): an auto-selector whose members all fail while the device has a network
 * (AutoSelectorRuntime.onExhausted). A rebuild URL-tests members and restarts the core in place, which drops every
 * connection and may fail to start; it only helps when it runs other members. The core keeps probing the members it
 * runs and switches to one by itself once it answers.
 */
object ExhaustedPool {

    /** How long a «no internet» finding rules rebuilds out: the longest rebuild pause, so one episode at most. */
    const val NO_INTERNET_TRUST_MS = 10 * 60_000L

    /**
     * Whether the network watcher's finding for the physical network now ([NetworkRegimeWatcher.currentNetworkFinding])
     * rules a rebuild out: no internet there, so no server can answer. Whitelists or a normal network do not, nor no
     * finding. The finding comes from probes the network itself answers, and nothing re-checks a Wi-Fi network once
     * the retries end, so it only counts for [NO_INTERNET_TRUST_MS] after its check ([ageMs]).
     */
    fun networkUnusable(finding: Regime?, ageMs: Long): Boolean =
        finding == Regime.NO_INTERNET && ageMs in 0 until NO_INTERNET_TRUST_MS

    /**
     * Whether [plan] builds exactly the members running now: [built], the generator having refused [rejected] (it
     * refuses them again). False when the plan fails.
     */
    fun buildsSame(plan: AutoSelectorPlan, built: Collection<Long>, rejected: Collection<Long>): Boolean {
        if (!plan.ok) return false
        val refused = rejected.toHashSet()
        return plan.build.filterTo(HashSet()) { it !in refused } == built.toHashSet()
    }

    /**
     * Whether a rebuild of [plan] may run other members than [built]: the pool holds more than one build (the rule of
     * AutoSelectorProfiles.demoteLastBuilt), or the build already differs, e.g. a subscription added servers. A
     * failed result only ranks a member last, so a pool that fits in one build is built whole again.
     */
    fun rebuildCanChange(plan: AutoSelectorPlan, built: Collection<Long>, rejected: Collection<Long>): Boolean =
        plan.ok && (plan.pool.size > plan.build.size || !buildsSame(plan, built, rejected))

    /** [rebuildCanChange] of the stored selector [selectorId]; false when it is gone. */
    fun rebuildCanChange(selectorId: Long, built: Collection<Long>, rejected: Collection<Long>): Boolean =
        planOf(selectorId)?.let { rebuildCanChange(it, built, rejected) } ?: false

    /** [buildsSame] of the stored selector [selectorId] as ranked now; false when it is gone. */
    fun buildsSame(selectorId: Long, built: Collection<Long>, rejected: Collection<Long>): Boolean =
        planOf(selectorId)?.let { buildsSame(it, built, rejected) } ?: false

    private fun planOf(selectorId: Long): AutoSelectorPlan? {
        val selector = AutoSelectorProfiles.load(selectorId) ?: return null
        return AutoSelectorPlanner(SettingsMapper.selectorStore()).plan(selectorId, selector)
    }

    /** A stored URL-test result: ProxyEntity.latency and its unix seconds. */
    class StoredResult(val latency: Int, val atS: Long)

    /**
     * The members of [stale] a rebuild URL-tests again: all but those whose stored result is a failure recorded within
     * [pauseS] before [nowS], the pause since the previous rebuild of this outage (0 on its first one). Their failure is
     * that recent because the core's probes found it (persisted health) or the last rebuild measured it.
     */
    fun retested(stale: Collection<Long>, results: Map<Long, StoredResult>, pauseS: Int, nowS: Long): List<Long> =
        stale.filter { id ->
            val result = results[id] ?: return@filter true
            val ageS = nowS - result.atS
            !(ProxyEntity.isUnavailable(result.latency) && result.atS > 0 && ageS in 0 until pauseS)
        }

    /** [retested] on the stored results. */
    fun retested(stale: Collection<Long>, pauseS: Int): List<Long> {
        if (pauseS <= 0 || stale.isEmpty()) return stale.toList()
        val results = ProfileManager.getProfiles(stale.distinct()).associate { it.id to StoredResult(it.latency, it.latencyAt) }
        return retested(stale, results, pauseS, System.currentTimeMillis() / 1000)
    }
}
