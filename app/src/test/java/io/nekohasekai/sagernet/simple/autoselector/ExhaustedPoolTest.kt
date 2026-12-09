package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlanner
import io.nekohasekai.sagernet.outbound.config.SelectorGroup
import io.nekohasekai.sagernet.outbound.config.SelectorMember
import io.nekohasekai.sagernet.outbound.config.SelectorStore
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.simple.autoselector.ExhaustedPool.StoredResult
import io.nekohasekai.sagernet.simple.regime.Regime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExhaustedPoolTest {

    private val group = 5L
    private val selectorId = 100L
    private val now = 1_000_000L

    /** [count] servers that all failed a minute ago. */
    private fun planOf(count: Int, buildLimit: Int) = run {
        val members = (1..count).map { id ->
            val socks = Socks().apply {
                name = "server $id"
                server = "203.0.113.$id"
                serverPort = 1080
            }
            SelectorMember(id.toLong(), socks, -1, now - 60, "")
        }
        val store = SelectorStore { gid -> if (gid != group) null else SelectorGroup(group, "servers", -1, -1, null, null, members) }
        val selector = AutoSelector().apply {
            gids = mutableListOf(group)
            this.buildLimit = buildLimit
        }
        AutoSelectorPlanner(store) { now }.plan(selectorId, selector)
    }

    @Test
    fun aPoolThatFitsInOneBuildIsBuiltWholeAgain() {
        val plan = planOf(count = 3, buildLimit = 300)
        assertTrue(plan.ok)
        assertEquals(3, plan.build.size)
        assertTrue(ExhaustedPool.buildsSame(plan, listOf(3L, 1L, 2L), emptyList()))
        assertFalse(ExhaustedPool.rebuildCanChange(plan, listOf(1L, 2L, 3L), emptyList()))
    }

    @Test
    fun aMemberTheGeneratorRefusedIsRefusedAgain() {
        val plan = planOf(count = 3, buildLimit = 300)
        assertTrue(ExhaustedPool.buildsSame(plan, listOf(1L, 2L), listOf(3L)))
        assertFalse(ExhaustedPool.rebuildCanChange(plan, listOf(1L, 2L), listOf(3L)))
    }

    /** A subscription refresh that only adds servers does not restart the selector: the exhausted rule must build them. */
    @Test
    fun aServerAddedSinceTheBuildIsBuilt() {
        val plan = planOf(count = 4, buildLimit = 300)
        assertEquals(plan.pool.size, plan.build.size)
        assertFalse(ExhaustedPool.buildsSame(plan, listOf(1L, 2L, 3L), emptyList()))
        assertTrue(ExhaustedPool.rebuildCanChange(plan, listOf(1L, 2L, 3L), emptyList()))
    }

    @Test
    fun aPoolLargerThanTheBuildMayRunOthers() {
        val plan = planOf(count = 5, buildLimit = 2)
        assertTrue(plan.ok)
        assertTrue(ExhaustedPool.rebuildCanChange(plan, plan.build, emptyList()))
    }

    @Test
    fun aFailedPlanRebuildsNothing() {
        val plan = AutoSelectorPlanner(SelectorStore.NONE) { now }.plan(selectorId, AutoSelector().apply { gids = mutableListOf(group) })
        assertFalse(plan.ok)
        assertFalse(ExhaustedPool.rebuildCanChange(plan, listOf(1L), emptyList()))
        // On the rebuild side a failed plan is no proof of the same build: the restart goes ahead as before.
        assertFalse(ExhaustedPool.buildsSame(plan, listOf(1L), emptyList()))
    }

    @Test
    fun aFailureWithinThePauseIsNotTestedAgain() {
        val results = mapOf(
            1L to StoredResult(-1, now - 30), // failed within the pause
            2L to StoredResult(-1, now - 200), // failed before it
            3L to StoredResult(120, now - 30), // works
            4L to StoredResult(-2, now - 30), // connect-only: a working result
            5L to StoredResult(-3, now - 30), // no network: says nothing
            6L to StoredResult(-1, 0), // no timestamp
            8L to StoredResult(-1, now + 30), // in the future: the clock stepped back
        )
        assertEquals(
            listOf(2L, 3L, 4L, 5L, 6L, 7L, 8L),
            ExhaustedPool.retested(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L), results, 120, now),
        )
    }

    @Test
    fun theFirstRebuildOfAnOutageTestsEveryMember() {
        val results = mapOf(1L to StoredResult(-1, now - 1))
        assertEquals(listOf(1L), ExhaustedPool.retested(listOf(1L), results, 0, now))
    }

    @Test
    fun onlyNoInternetInThisNetworkRulesTheRebuildOut() {
        assertTrue(ExhaustedPool.networkUnusable(Regime.NO_INTERNET, 0))
        assertFalse(ExhaustedPool.networkUnusable(Regime.NORMAL, 0))
        assertFalse(ExhaustedPool.networkUnusable(Regime.WHITELIST, 0))
        // No finding: the classic interface, another traffic mode, or no check ended yet in this network.
        assertFalse(ExhaustedPool.networkUnusable(null, 0))
    }

    /** The probes are answered by the network itself, and nothing re-checks a Wi-Fi network once the retries end. */
    @Test
    fun anOldNoInternetFindingNoLongerRulesTheRebuildOut() {
        val bound = ExhaustedPool.NO_INTERNET_TRUST_MS
        assertTrue(ExhaustedPool.networkUnusable(Regime.NO_INTERNET, bound - 1))
        assertFalse(ExhaustedPool.networkUnusable(Regime.NO_INTERNET, bound))
        assertFalse(ExhaustedPool.networkUnusable(Regime.NO_INTERNET, -1))
    }
}
