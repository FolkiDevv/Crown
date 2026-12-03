package io.nekohasekai.sagernet.simple.home

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import io.nekohasekai.sagernet.outbound.types.Vless
import io.nekohasekai.sagernet.outbound.types.WireGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmUrlTestTest {

    private val vless = ProxyEntity(id = 1L).putOutbound(Vless())
    private val wireGuard = ProxyEntity(id = 2L).putOutbound(WireGuard())
    private val openVpn = ProxyEntity(id = 3L).putOutbound(OpenVpn())
    private val profiles = listOf(vless, wireGuard, openVpn).associateBy { it.id }

    private fun chain(vararg hops: Long) = ProxyEntity(id = 10L).putOutbound(Chain().apply { list = arrayListOf(*hops.toTypedArray()) })

    private fun onPath(profile: ProxyEntity, group: ProxyGroup? = null) =
        WarmUrlTest.tunnelOnPath(profile, group, profiles::get)

    @Test
    fun plainServerIsMeasured() {
        assertFalse(onPath(vless))
        assertFalse(onPath(chain(1L)))
        assertFalse(onPath(vless, ProxyGroup(frontProxyId = 1L)))
    }

    @Test
    fun endpointItselfIsNot() {
        assertTrue(onPath(wireGuard))
        assertTrue(onPath(openVpn))
    }

    @Test
    fun endpointHopOrGroupProxyIsNot() {
        assertTrue(onPath(chain(1L, 2L)))
        assertTrue(onPath(vless, ProxyGroup(landingProxyId = 3L)))
        assertTrue(onPath(vless, ProxyGroup(frontProxyId = 2L)))
    }

    @Test
    fun fullConfigIsNot() {
        val full = ProxyEntity(id = 4L).putOutbound(Custom().apply { subtype = Custom.CUSTOM_FULL_CONFIG })
        val outbound = ProxyEntity(id = 5L).putOutbound(Custom().apply { subtype = Custom.CUSTOM_OUTBOUND })
        assertTrue(onPath(full))
        assertFalse(onPath(outbound))
    }

    @Test
    fun missingProfilesAreSkipped() {
        assertFalse(onPath(chain(1L, 99L), ProxyGroup(frontProxyId = 98L)))
    }
}
