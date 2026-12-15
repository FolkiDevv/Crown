package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.outbound.config.SelectorGroup
import io.nekohasekai.sagernet.outbound.config.SelectorMember
import io.nekohasekai.sagernet.outbound.config.SelectorStore
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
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
 * Crown#153: the selectors Crown builds run on the core's own `crown-auto-selector`, which rejects options it does not
 * know; the others stay on `auto-selector`, which no longer knows `restore_selected` (core patch 0003 is gone).
 */
class CrownAutoSelectorTest {

    private val now = 1_000_000L

    /** Every option of crownauto.Options (core/crown/selector/crownauto/options.go of FolkiDevv/CrownDesktop). */
    private val ownOptions = setOf(
        "type", "tag", "outbounds", "strategy", "tiers", "url", "timeout", "watch_interval", "refresh_interval",
        "tolerance", "warm", "pinned", "restore_selected", "dial_retries", "prefer_last",
    )

    private fun socks(id: Long) = Socks().apply {
        name = "server $id"
        server = "203.0.113.$id"
        serverPort = 1080
    }

    private fun selector() = AutoSelector().apply {
        name = "Авто"
        gids = arrayListOf(GROUP)
        strategy = AutoSelector.STRATEGY_LATENCY
        passive = true
        connectivityURL = "https://ya.ru/"
    }

    private fun groupOf(selector: AutoSelector, crownAuto: Boolean, staleBefore: Long = 0L): JSONObject {
        val members = listOf(
            SelectorMember(A, socks(A), 40, now - 600, ""),
            SelectorMember(B, socks(B), 70, now - 60, ""),
        )
        val store = object : SelectorStore {
            override fun group(gid: Long) = if (gid != GROUP) null else SelectorGroup(GROUP, "servers", -1, -1, null, null, members)
            override fun staleBefore(selectorId: Long, now: Long) = staleBefore
            override fun crownAuto(selectorId: Long) = crownAuto
        }
        val profiles = ProfileProvider { id ->
            when (id) {
                SELECTOR_ID -> selector
                A, B -> socks(id)
                else -> null
            }
        }
        val generator = ConfigGenerator(
            profiles,
            GeneratorSettings(directTestUrl = "https://example.com/", dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList()), store),
            clock = { now },
        )
        val config = generator.build(SELECTOR_ID)
        assertNull(config.error)
        val outbounds = JSONObject(config.coreConfig).getJSONArray("outbounds")
        return (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            .single { it.optString("type") == CrownAutoSelector.TYPE || it.optString("type") == "auto-selector" }
    }

    @Test
    fun aSelectorCrownBuildsRunsOnTheOwnTypeWithItsOwnOptionsOnly() {
        val group = groupOf(selector(), crownAuto = true)
        assertEquals(CrownAutoSelector.TYPE, group.getString("type"))
        assertEquals(emptySet<String>(), group.keys().asSequence().toSet() - ownOptions)
        assertEquals(2, group.getJSONArray("outbounds").length())
        assertEquals(2, group.getJSONArray("warm").length())
        // Nothing of another network was dropped: the core keeps its own restore of the last pick.
        assertFalse(group.has("restore_selected"))
    }

    @Test
    fun resultsOfAnotherNetworkDroppedMeanNoRestoreOfTheLastPick() {
        val group = groupOf(selector(), crownAuto = true, staleBefore = now - 300)
        assertEquals(1, group.getJSONArray("warm").length())
        assertFalse(group.getBoolean("restore_selected"))
    }

    @Test
    fun anotherSelectorStaysOnAutoSelectorWithoutRestoreSelected() {
        val group = groupOf(selector(), crownAuto = false, staleBefore = now - 300)
        assertEquals("auto-selector", group.getString("type"))
        assertFalse(group.has("restore_selected"))
        assertTrue(group.has("interval"))
    }

    /** The own type has no balancing: such a selector stays on auto-selector, as crownauto.Convert keeps it. */
    @Test
    fun aBalancingSelectorStaysOnAutoSelector() {
        val group = groupOf(selector().apply { balance = true }, crownAuto = true)
        assertEquals("auto-selector", group.getString("type"))
    }

    @Test
    fun thePriorityStrategyCarriesItsTiers() {
        val tiers = listOf(JsonArray().add("pool-0"), JsonArray())
        val group = CrownAutoSelector.group(
            tag = "proxy", members = JsonArray().add("pool-0").add("pool-1"), url = "https://example.com/",
            toleranceMs = 150, tiers = tiers, warm = JsonArray(), restoreSelected = true, pinned = "pool-1",
        )
        val json = JSONObject(group.toCompact())
        assertEquals(AutoSelector.STRATEGY_PRIORITY, json.getString("strategy"))
        assertEquals("""[["pool-0"],[]]""", json.getJSONArray("tiers").toString())
        assertEquals(150, json.getInt("tolerance"))
        assertEquals("pool-1", json.getString("pinned"))
        assertFalse(json.has("warm"))
        assertEquals(emptySet<String>(), json.keys().asSequence().toSet() - ownOptions)
    }

    @Test
    fun theLatencyStrategyWritesNoTiers() {
        val group = CrownAutoSelector.group(
            tag = "proxy", members = JsonArray().add("pool-0"), url = "",
            toleranceMs = 0, tiers = null, warm = JsonArray().add(jsonObjectOf("tag" to "pool-0", "rtt" to 40, "age" to 5)),
            restoreSelected = true, pinned = "",
        )
        assertEquals(setOf("type", "tag", "outbounds", "warm"), group.keys().toSet())
    }

    private companion object {
        const val GROUP = 5L
        const val SELECTOR_ID = 100L
        const val A = 1L
        const val B = 2L
    }
}
