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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The check timeout of the selectors (#124): the managed «Авто» give up on a silent server after
 * [ManagedAuto.PROBE_TIMEOUT_MS], the others keep the core's default (no `timeout` in their config).
 */
class ManagedAutoProbeTimeoutTest {

    @Test
    fun aManagedSelectorGetsTheShortTimeout() {
        assertEquals(ManagedAuto.PROBE_TIMEOUT_MS, ManagedAuto.probeTimeoutMs(managed = true))
    }

    @Test
    fun anotherSelectorKeepsTheCoreDefault() {
        assertNull(ManagedAuto.probeTimeoutMs(managed = false))
    }

    /**
     * The value stays above the slowest whole check measured on a working server (2.84 s on `edge`) and below the
     * watch interval, so a failed check of the active server ends before the next one is due.
     */
    @Test
    fun theTimeoutFitsBetweenAnEdgeCheckAndTheWatchInterval() {
        assertTrue(ManagedAuto.PROBE_TIMEOUT_MS > 2840)
        assertTrue(ManagedAuto.PROBE_TIMEOUT_MS < ManagedAuto.WATCH_INTERVAL_SEC * 1000)
    }

    /** A selector the user made: its config has no `timeout`, so the core's own default applies. */
    @Test
    fun aUserSelectorsConfigHasNoTimeout() {
        val group = autoSelectorGroupOf(AutoSelector().apply {
            name = "mine"
            gids = arrayListOf(GROUP)
            strategy = AutoSelector.STRATEGY_LATENCY
        })
        assertFalse(group.has("timeout"))
        // The neighbouring key of the same touch point is still there.
        assertTrue(group.has("watch_interval"))
    }

    private fun autoSelectorGroupOf(selector: AutoSelector): JSONObject {
        val socks = Socks().apply {
            name = "server"
            server = "203.0.113.10"
            serverPort = 1080
        }
        val profiles = ProfileProvider { id ->
            when (id) {
                SELECTOR_ID -> selector
                1L -> socks
                else -> null
            }
        }
        val selectors = SelectorStore { gid ->
            if (gid != GROUP) null else SelectorGroup(GROUP, "servers", -1, -1, null, null, listOf(SelectorMember(1L, socks, 0, 0, "")))
        }
        val generator = ConfigGenerator(
            profiles,
            // A set DNS timeout: an empty one is checked through an Android string (Validation.duration).
            GeneratorSettings(directTestUrl = "https://example.com/", dnsQueryTimeout = "5s"),
            routing = RoutingInput(RouteProfile.defaultProfile(), RuleSetCatalog(emptyList()), selectors),
        )
        val config = generator.build(SELECTOR_ID)
        assertNull(config.error)
        val outbounds = JSONObject(config.coreConfig).getJSONArray("outbounds")
        return (0 until outbounds.length()).map { outbounds.getJSONObject(it) }.single { it.optString("type") == "auto-selector" }
    }

    private companion object {
        const val GROUP = 5L
        const val SELECTOR_ID = 100L
    }
}
