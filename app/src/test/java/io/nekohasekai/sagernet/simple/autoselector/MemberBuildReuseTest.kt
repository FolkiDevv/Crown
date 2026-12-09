package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.MemberCheck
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An auto-selector member is built once per config: the core check and the member's chain use that build (#125). */
class MemberBuildReuseTest {

    private val group = 5L
    private val selectorId = 100L

    private val servers = (1L..3L).associateWith { id ->
        Socks().apply {
            name = "server $id"
            server = "203.0.113.$id"
            serverPort = 1080
        }
    }

    /** Records what the core check got; rejects [rejecting]. */
    private class RecordingCheck(private val rejecting: Set<Long> = emptySet()) : MemberCheck {
        var built: Map<Long, BuildResult>? = null
        var members: List<Long> = emptyList()

        override fun rejected(members: List<Pair<Long, Outbound>>, ctx: BuildContext): Map<Long, String> =
            rejected(members, ctx, emptyMap())

        override fun rejected(members: List<Pair<Long, Outbound>>, ctx: BuildContext, built: Map<Long, BuildResult>): Map<Long, String> {
            if (this.built == null) this.built = built
            this.members = members.map { it.first }
            return members.filter { it.first in rejecting }.associate { it.first to "rejected by the core" }
        }
    }

    /** The selector's member servers in the built config. */
    private fun build(check: MemberCheck): List<String> {
        val selector = AutoSelector().apply {
            name = "Авто"
            gids = arrayListOf(group)
            strategy = AutoSelector.STRATEGY_LATENCY
        }
        val profiles = ProfileProvider { id -> if (id == selectorId) selector else servers[id] }
        val selectors = SelectorStore { gid ->
            if (gid != group) null
            else SelectorGroup(group, "servers", -1, -1, null, null, servers.map { (id, s) -> SelectorMember(id, s, 0, 0, "") })
        }
        val generator = ConfigGenerator(
            profiles,
            GeneratorSettings(dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList()), selectors, check),
        )
        val config = generator.build(selectorId)
        assertNull(config.error)
        val outbounds = JSONObject(config.coreConfig).getJSONArray("outbounds")
        return (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            .filter { it.optString("type") == "socks" }.map { it.getString("server") }
    }

    @Test
    fun theCoreCheckGetsTheStructuralBuildsAndTheChainsUseThem() {
        val check = RecordingCheck()
        assertEquals(servers.values.map { it.server }.sorted(), build(check).sorted())
        val built = check.built!!
        assertEquals(servers.keys, built.keys)
        for ((id, result) in built) {
            assertTrue(result.ok)
            // The member's chain took this very JSON and named it: no second build.
            assertTrue("member $id", result.json.string("tag").startsWith("pool"))
        }
    }

    @Test
    fun aMemberTheCoreRejectsIsLeftOut() {
        val check = RecordingCheck(rejecting = setOf(2L))
        assertEquals(listOf("203.0.113.1", "203.0.113.3"), build(check).sorted())
        assertEquals(servers.keys.toList(), check.members.sorted())
    }
}
