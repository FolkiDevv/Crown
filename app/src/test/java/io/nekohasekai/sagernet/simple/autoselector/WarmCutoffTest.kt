package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlanner
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.outbound.config.SelectorGroup
import io.nekohasekai.sagernet.outbound.config.SelectorMember
import io.nekohasekai.sagernet.outbound.config.SelectorStore
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RuleSetCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #126: the managed «Авто» starts only from results taken in the network the device is in now. Results from before
 * the cutoff are neither the core's warm health nor the order of the build.
 */
class WarmCutoffTest {

    private val now = 1_000_000L
    private val bootMs = (now - 3600) * 1000

    @Test
    fun theSameNetworkCountsFromWhenTheSessionFirstSawIt() {
        assertEquals(now - 600, WarmCutoff.of(7L to (now - 600) * 1000 + 999, 7L, now, bootMs))
    }

    @Test
    fun anotherNetworkCountsNothing() {
        assertEquals(now, WarmCutoff.of(7L to (now - 600) * 1000, 8L, now, bootMs))
    }

    @Test
    fun anUnknownNetworkCountsNothing() {
        assertEquals(now, WarmCutoff.of(null, 8L, now, bootMs))
        assertEquals(now, WarmCutoff.of(7L to (now - 600) * 1000, null, now, bootMs))
    }

    /** Handles start over at boot: the same handle seen before it is another network. */
    @Test
    fun aHandleSeenBeforeTheBootCountsNothing() {
        assertEquals(now, WarmCutoff.of(7L to bootMs - 1, 7L, now, bootMs))
    }

    @Test
    fun aSightingAfterNowNeverCutsPastNow() {
        assertEquals(now, WarmCutoff.of(7L to (now + 60) * 1000, 7L, now, bootMs))
    }

    // The planner and the generator with a cutoff: [A] fast in the other network, [B] after it in the group and
    // measured nowhere yet, [C] failed in the other network.

    private val cutoff = now - 300

    private fun socks(id: Long) = Socks().apply {
        name = "server $id"
        server = "203.0.113.$id"
        serverPort = 1080
    }

    private val members = listOf(
        SelectorMember(C, socks(C), -1, now - 600, ""),
        SelectorMember(B, socks(B), 0, 0, ""),
        SelectorMember(A, socks(A), 40, now - 600, ""),
    )

    private fun store(staleBefore: Long, list: List<SelectorMember> = members) = object : SelectorStore {
        override fun group(gid: Long) = if (gid != GROUP) null else SelectorGroup(GROUP, "servers", -1, -1, null, null, list)
        override fun staleBefore(selectorId: Long, now: Long) = staleBefore

        // The managed «Авто» runs on the core's own type (Crown#153): restore_selected is its option.
        override fun crownAuto(selectorId: Long) = true
    }

    private fun selector() = AutoSelector().apply {
        name = "Авто"
        gids = arrayListOf(GROUP)
        strategy = AutoSelector.STRATEGY_LATENCY
    }

    @Test
    fun withoutACutoffTheOtherNetworksResultsOrderTheBuild() {
        val plan = AutoSelectorPlanner(store(0L)) { now }.plan(SELECTOR_ID, selector())
        assertEquals(listOf(A, B, C), plan.build)
    }

    @Test
    fun resultsBeforeTheCutoffRankAsUntested() {
        val plan = AutoSelectorPlanner(store(cutoff)) { now }.plan(SELECTOR_ID, selector())
        // Group order: neither the old success moves A up nor the old failure moves C down.
        assertEquals(listOf(C, B, A), plan.build)
    }

    @Test
    fun aResultAfterTheCutoffStillRanks() {
        val list = members.map { if (it.id == A) SelectorMember(A, socks(A), 40, now - 60, "") else it }
        val plan = AutoSelectorPlanner(store(cutoff, list)) { now }.plan(SELECTOR_ID, selector())
        assertEquals(listOf(A, C, B), plan.build)
    }

    @Test
    fun aPoolRankedBeforeTheCutoffIsNoPrior() {
        val ranked = selector().apply {
            pool = mutableListOf(A, C, B)
            poolRankedAt = cutoff - 1
        }
        assertEquals(listOf(C, B, A), AutoSelectorPlanner(store(cutoff)) { now }.plan(SELECTOR_ID, ranked).build)
        val fresh = selector().apply {
            pool = mutableListOf(A, C, B)
            poolRankedAt = cutoff
        }
        assertEquals(listOf(A, C, B), AutoSelectorPlanner(store(cutoff)) { now }.plan(SELECTOR_ID, fresh).build)
    }

    @Test
    fun aRerankBeforeTheStartKeepsTheCutoff() {
        val ranked = selector()
        assertEquals(listOf(C, B, A), AutoSelectorPlanner(store(cutoff)) { now }.rerank(SELECTOR_ID, ranked))
        assertEquals(now, ranked.poolRankedAt)
    }

    /** A member "working" in the other network does not make the build look changed (no finishEarly rebuild). */
    @Test
    fun aMemberThatWorkedInTheOtherNetworkDoesNotChangeTheBuild() {
        val small = selector().apply { buildLimit = 2 }
        val list = members.map { if (it.id == C) SelectorMember(C, socks(C), 0, 0, "") else it }
        assertTrue(AutoSelectorPlanner(store(0L, list)) { now }.buildChanged(SELECTOR_ID, small, listOf(C, B)))
        assertFalse(AutoSelectorPlanner(store(cutoff, list)) { now }.buildChanged(SELECTOR_ID, small, listOf(C, B)))
    }

    /** No extra measurement before the start: what needs ranking does not depend on the cutoff. */
    @Test
    fun theCutoffAddsNoRankingBeforeTheStart() {
        val small = selector().apply { buildLimit = 2 }
        val list = members.map { if (it.id == B) SelectorMember(B, socks(B), 70, now - 600, "") else it }
        assertFalse(AutoSelectorPlanner(store(0L, list)) { now }.plan(SELECTOR_ID, small).needsRanking)
        assertFalse(AutoSelectorPlanner(store(cutoff, list)) { now }.plan(SELECTOR_ID, small).needsRanking)
    }

    @Test
    fun theWarmHealthLeavesOutResultsBeforeTheCutoff() {
        val list = members + SelectorMember(D, socks(D), 55, now - 60, "")
        val group = groupOf(store(cutoff, list))
        val warm = group.optJSONArray("warm")
        assertEquals(1, warm?.length())
        assertEquals(55, warm!!.getJSONObject(0).getInt("rtt"))
        assertEquals(60, warm.getJSONObject(0).getInt("age"))
        // Results were dropped: the core must not start from the cache file's pick of the other network either.
        assertFalse(group.getBoolean("restore_selected"))
    }

    @Test
    fun withTheCutoffAtTheBuildNoWarmHealthIsPassed() {
        val group = groupOf(store(now))
        assertNull(group.optJSONArray("warm"))
        assertFalse(group.getBoolean("restore_selected"))
    }

    /** Nothing dropped (no stored results at all): the core keeps its own restore of the last pick. */
    @Test
    fun withNothingDroppedTheLastPickIsRestoredAsBefore() {
        val group = groupOf(store(now, listOf(SelectorMember(B, socks(B), 0, 0, ""), SelectorMember(A, socks(A), 0, 0, ""))))
        assertFalse(group.has("restore_selected"))
    }

    @Test
    fun withoutACutoffEveryValidResultIsWarm() {
        val group = groupOf(store(0L))
        assertEquals(2, group.optJSONArray("warm")?.length())
        assertFalse(group.has("restore_selected"))
    }

    private fun groupOf(selectors: SelectorStore): JSONObject {
        val selector = selector()
        val profiles = ProfileProvider { id ->
            when (id) {
                SELECTOR_ID -> selector
                A, B, C, D -> socks(id)
                else -> null
            }
        }
        val generator = ConfigGenerator(
            profiles,
            GeneratorSettings(directTestUrl = "https://example.com/", dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList()), selectors),
            clock = { now },
        )
        val config = generator.build(SELECTOR_ID)
        assertNull(config.error)
        val outbounds = JSONObject(config.coreConfig).getJSONArray("outbounds")
        return (0 until outbounds.length()).map { outbounds.getJSONObject(it) }.single { it.optString("type") == CrownAutoSelector.TYPE }
    }

    private companion object {
        const val GROUP = 5L
        const val SELECTOR_ID = 100L
        const val A = 1L
        const val B = 2L
        const val C = 3L
        const val D = 4L
    }
}
