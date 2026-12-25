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
    fun aBackupNeitherCarriesNorChangesWhoMayUseThePort() {
        val keys = setOf(Key.SERVICE_MODE, "disable_mixed_inbound", "inbound_auth", "inbound_user", "inbound_pass")
        assertEquals(keys, SettingsRegistry.DEVICE_LOCAL_KEYS.intersect(keys))
    }

    @Test
    fun onlyAProxyWithAPasswordStaysOnAfterAnUpgrade() {
        fun keeps(vararg stored: Pair<String, String>) = SettingsRegistry.keepsMixedInbound(mapOf(*stored)::get)
        val password = arrayOf("inbound_auth" to "true", "inbound_user" to "me", "inbound_pass" to "secret")
        assertTrue(keeps(*password))
        assertTrue(keeps(*password, "disable_mixed_inbound" to "false"))
        assertFalse(keeps(*password, "disable_mixed_inbound" to "true"))
        assertFalse(keeps(*password, "inbound_auth" to "false"))
        assertFalse(keeps("inbound_auth" to "true", "inbound_user" to "me"))
        assertFalse(keeps())
        assertFalse(
            keeps(
                "disable_mixed_inbound" to "false", "inbound_address" to SettingsRegistry.LAN_ADDRESS,
                Key.APPEND_HTTP_PROXY to "true",
            )
        )
    }
}
