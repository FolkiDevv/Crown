package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.simple.regime.NetworkRecheck.Capabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkRecheckTest {

    @Test
    fun retriesGrowAndStopAfterFour() {
        assertEquals(4, NetworkRecheck.MAX_RETRIES)
        assertEquals(5_000L, NetworkRecheck.retryDelayMs(1))
        assertEquals(15_000L, NetworkRecheck.retryDelayMs(2))
        assertEquals(30_000L, NetworkRecheck.retryDelayMs(3))
        assertEquals(60_000L, NetworkRecheck.retryDelayMs(4))
        assertNull(NetworkRecheck.retryDelayMs(5))
        assertNull(NetworkRecheck.retryDelayMs(0))
    }

    private val unvalidated = Capabilities(validated = false, captivePortal = false)
    private val validated = Capabilities(validated = true, captivePortal = false)
    private val portal = Capabilities(validated = false, captivePortal = true)

    @Test
    fun firstReportIsNoReason() {
        assertNull(NetworkRecheck.capabilityReason(null, validated))
        assertNull(NetworkRecheck.capabilityReason(null, unvalidated))
    }

    @Test
    fun becomingValidatedChecks() {
        assertEquals("network validated", NetworkRecheck.capabilityReason(unvalidated, validated))
        assertEquals("network validated", NetworkRecheck.capabilityReason(portal, validated))
    }

    @Test
    fun leavingPortalChecks() {
        assertEquals("captive portal left", NetworkRecheck.capabilityReason(portal, unvalidated))
    }

    @Test
    fun otherChangesDoNot() {
        assertNull(NetworkRecheck.capabilityReason(validated, validated))
        assertNull(NetworkRecheck.capabilityReason(unvalidated, unvalidated))
        assertNull(NetworkRecheck.capabilityReason(validated, unvalidated))
        assertNull(NetworkRecheck.capabilityReason(unvalidated, portal))
    }
}
