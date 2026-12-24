package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.SettingsRegistry.Listener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Any app on the phone can use the mixed inbound, so a VPN opens it only for a user who asked for it. */
class MixedInboundDefaultTest {

    private fun port(vararg stored: Pair<String, String>) =
        SettingsRegistry.listenerPort(Listener.MIXED, (mapOf("inbound_socks_port" to "2080") + stored)::get)

    @Test
    fun aVpnOpensNoProxyPortByDefault() {
        assertNull(port())
        assertNull(port(Key.SERVICE_MODE to Key.MODE_VPN))
    }

    @Test
    fun theUsersChoiceAndTheProxyOnlyModeOpenIt() {
        assertEquals(2080, port("disable_mixed_inbound" to "false"))
        assertEquals(2080, port(Key.SERVICE_MODE to Key.MODE_PROXY))
    }

    @Test
    fun onlySettingsThatNeedThePortKeepItOnAfterAnUpgrade() {
        fun uses(vararg stored: Pair<String, String>) = SettingsRegistry.usesMixedInbound(mapOf(*stored)::get)
        assertTrue(uses("inbound_address" to SettingsRegistry.LAN_ADDRESS))
        assertTrue(uses("inbound_auth" to "true"))
        assertTrue(uses(Key.APPEND_HTTP_PROXY to "true"))
        assertFalse(uses())
        // Opening the settings screen stores the port, and the switches may have been turned off again.
        assertFalse(
            uses(
                "inbound_socks_port" to "2080", "inbound_address" to SettingsRegistry.LOOPBACK_ADDRESS,
                "inbound_auth" to "false", Key.APPEND_HTTP_PROXY to "false",
            )
        )
    }
}
