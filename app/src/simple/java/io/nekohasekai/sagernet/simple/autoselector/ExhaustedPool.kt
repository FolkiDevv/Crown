package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorProfiles
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlan
import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlanner

/**
 * Crown (touch point 33): an auto-selector whose members all fail while the device has a network
 * (AutoSelectorRuntime.onExhausted). A rebuild URL-tests members and restarts the core in place, which drops every
 * connection and may fail to start; it only helps when it runs other members. The core keeps probing the members it
 * runs and switches to one by itself once it answers.
 */
object ExhaustedPool {

    /**
     * Whether a rebuild of [plan] may run other members than the build it replaces: the pool holds more than one build
     * (the rule of AutoSelectorProfiles.demoteLastBuilt). A failed result only ranks a member last, so a pool that fits
     * in one build is built whole again.
     */
    fun rebuildCanChange(plan: AutoSelectorPlan): Boolean = plan.ok && plan.pool.size > plan.build.size

    /** [rebuildCanChange] of the stored selector [selectorId]; false when it is gone. */
    fun rebuildCanChange(selectorId: Long): Boolean {
        val selector = AutoSelectorProfiles.load(selectorId) ?: return false
        return rebuildCanChange(AutoSelectorPlanner(SettingsMapper.selectorStore()).plan(selectorId, selector))
    }

    /** Whether the stored selector [selectorId], as ranked now, builds other members than [built]; false when it is gone. */
    fun buildChanges(selectorId: Long, built: Collection<Long>): Boolean {
        val selector = AutoSelectorProfiles.load(selectorId) ?: return false
        return AutoSelectorPlanner(SettingsMapper.selectorStore()).buildChanged(selectorId, selector, built)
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
            !(isFailure(result.latency) && result.atS > 0 && nowS - result.atS < pauseS)
        }

    /** [retested] on the stored results. */
    fun retested(stale: Collection<Long>, pauseS: Int): List<Long> {
        if (pauseS <= 0 || stale.isEmpty()) return stale.toList()
        val results = ProfileManager.getProfiles(stale.distinct()).associate { it.id to StoredResult(it.latency, it.latencyAt) }
        return retested(stale, results, pauseS, System.currentTimeMillis() / 1000)
    }

    private fun isFailure(latency: Int): Boolean =
        latency < 0 && latency != ProxyEntity.LATENCY_CONNECT_ONLY && latency != ProxyEntity.LATENCY_INCONCLUSIVE
}
