package io.nekohasekai.sagernet.simple.modes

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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The network check of a managed «Авто» in the built config: the address of the configuration, never the global
 * direct test URL, which the whitelists may close (the core would then take the network for down).
 */
class ManagedAutoConfigTest {

    private val group = 5L
    private val selectorId = 100L
    private val blocked = "https://blocked.example/"

    /**
     * [selector] built in the latency strategy: the tier labels of the priority one are Android strings, and the network
     * check does not depend on the strategy.
     */
    private fun connectivityUrlOf(selector: AutoSelector): String? {
        selector.strategy = AutoSelector.STRATEGY_LATENCY
        val socks = Socks().apply {
            name = "server"
            server = "203.0.113.10"
            serverPort = 1080
        }
        val profiles = ProfileProvider { id ->
            when (id) {
                selectorId -> selector
                1L -> socks
                else -> null
            }
        }
        val selectors = SelectorStore { gid ->
            if (gid != group) null else SelectorGroup(group, "servers", -1, -1, null, null, listOf(SelectorMember(1L, socks, 0, 0, "")))
        }
        val generator = ConfigGenerator(
            profiles,
            // A set DNS timeout: an empty one is checked through an Android string (Validation.duration).
            GeneratorSettings(directTestUrl = blocked, dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList()), selectors),
        )
        val config = generator.build(selectorId)
        assertNull(config.error)
        val outbounds = JSONObject(config.coreConfig).getJSONArray("outbounds")
        val group = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }.single { it.optString("type") == "auto-selector" }
        return if (group.has("connectivity_url")) group.getString("connectivity_url") else null
    }

    @Test
    fun theManagedSelectorChecksTheNetworkWithTheConfiguredAddress() {
        val selector = ManagedAuto.create("Авто", listOf(group), "^(?!.*(wl)).*$", "https://ya.ru/")
        assertEquals("https://ya.ru/", connectivityUrlOf(selector))
    }

    /** What the managed selectors did before: without an address of their own the global one was checked. */
    @Test
    fun withoutAnAddressTheGlobalOneWouldBeChecked() {
        val selector = ManagedAuto.create("Авто", listOf(group), "^(?!.*(wl)).*$", "https://ya.ru/").apply { connectivityURL = "" }
        assertEquals(blocked, connectivityUrlOf(selector))
    }
}
