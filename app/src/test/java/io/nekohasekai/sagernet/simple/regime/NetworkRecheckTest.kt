package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.simple.regime.NetworkRecheck.Capabilities
import io.nekohasekai.sagernet.simple.regime.NetworkRecheck.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun firstReportIsNoTrigger() {
        assertNull(NetworkRecheck.trigger(null, validated))
        assertNull(NetworkRecheck.trigger(null, unvalidated))
    }

    @Test
    fun becomingValidatedTriggers() {
        assertEquals(Trigger.VALIDATED, NetworkRecheck.trigger(unvalidated, validated))
    }

    @Test
    fun leavingPortalTriggersEvenWhenValidatedAtOnce() {
        assertEquals(Trigger.PORTAL_LEFT, NetworkRecheck.trigger(portal, unvalidated))
        assertEquals(Trigger.PORTAL_LEFT, NetworkRecheck.trigger(portal, validated))
    }

    @Test
    fun otherChangesDoNotTrigger() {
        assertNull(NetworkRecheck.trigger(validated, validated))
        assertNull(NetworkRecheck.trigger(unvalidated, unvalidated))
        assertNull(NetworkRecheck.trigger(validated, unvalidated))
        assertNull(NetworkRecheck.trigger(unvalidated, portal))
    }

    /** An ordinary network: VALIDATED comes while its own check runs, or after it found a verdict. */
    @Test
    fun validatedDoesNotDoubleTheCheckOfAWorkingNetwork() {
        assertFalse(NetworkRecheck.startsCheck(Trigger.VALIDATED, checkRunning = true, awaitingVerdict = false))
        assertFalse(NetworkRecheck.startsCheck(Trigger.VALIDATED, checkRunning = false, awaitingVerdict = false))
        assertFalse(NetworkRecheck.startsCheck(Trigger.VALIDATED, checkRunning = true, awaitingVerdict = true))
    }

    @Test
    fun validatedChecksANetworkWithoutVerdict() {
        assertTrue(NetworkRecheck.startsCheck(Trigger.VALIDATED, checkRunning = false, awaitingVerdict = true))
    }

    @Test
    fun leavingPortalAlwaysChecks() {
        assertTrue(NetworkRecheck.startsCheck(Trigger.PORTAL_LEFT, checkRunning = true, awaitingVerdict = false))
        assertTrue(NetworkRecheck.startsCheck(Trigger.PORTAL_LEFT, checkRunning = false, awaitingVerdict = false))
    }
}
