package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.simple.regime.RegimeHold.Arrival
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegimeHoldTest {

    private val wifi = 10L
    private val cell = 20L
    private val wifi2 = 30L

    @Test
    fun aChangeAwayFromTheNetworkInForceStartsAHold() {
        assertEquals(Arrival.START, RegimeHold.arrival(cell, held = null, stored = wifi, known = null))
    }

    @Test
    fun withoutAStoredResultOfAnotherNetworkThereIsNoHold() {
        assertEquals(Arrival.NONE, RegimeHold.arrival(cell, held = null, stored = null, known = null))
        // A gap without a network and back to the same one: the stored result is of it already.
        assertEquals(Arrival.NONE, RegimeHold.arrival(wifi, held = null, stored = wifi, known = Regime.WHITELIST))
    }

    @Test
    fun aQuickFlapBackToTheNetworkInForceChangesNothing() {
        // wifi (whitelist, in force) -> cell -> wifi again within the settle time.
        assertEquals(Arrival.START, RegimeHold.arrival(cell, held = null, stored = wifi, known = null))
        assertEquals(Arrival.BACK, RegimeHold.arrival(wifi, held = wifi, stored = wifi, known = Regime.WHITELIST))
        assertEquals(Arrival.BACK, RegimeHold.arrival(wifi, held = wifi, stored = wifi, known = Regime.NORMAL))
    }

    @Test
    fun backToTheNetworkInForceWithoutAFindingOfThisRunIsChecked() {
        assertEquals(Arrival.BACK_CHECK, RegimeHold.arrival(wifi, held = wifi, stored = wifi, known = null))
        assertEquals(Arrival.BACK_CHECK, RegimeHold.arrival(wifi, held = wifi, stored = wifi, known = Regime.NO_INTERNET))
    }

    @Test
    fun twoQuickChangesKeepTheResultOfTheNetworkInForce() {
        // wifi -> cell -> wifi2 (a new handle): the hold keeps wifi's result, only the settle starts again.
        assertEquals(Arrival.START, RegimeHold.arrival(cell, held = null, stored = wifi, known = null))
        assertEquals(Arrival.CONTINUE, RegimeHold.arrival(wifi2, held = wifi, stored = wifi, known = null))
    }

    @Test
    fun aResultOfTheNewNetworkStoredWhileTheOldOneCameBackEndsTheHold() {
        // wifi (whitelist, in force) -> cell; cell's result is stored just as wifi comes back: cell's result is in
        // force now, so wifi is not "back to its own result" — it starts a hold of cell's result and is checked.
        assertEquals(Arrival.START, RegimeHold.arrival(wifi, held = wifi, stored = cell, known = Regime.WHITELIST))
        // The same race while going on to a third network: a hold of cell's result, not of wifi's.
        assertEquals(Arrival.START, RegimeHold.arrival(wifi2, held = wifi, stored = cell, known = null))
        // Stored result of the very network that arrives: no hold.
        assertEquals(Arrival.NONE, RegimeHold.arrival(cell, held = wifi, stored = cell, known = null))
    }

    @Test
    fun aResultWaitsUntilItsNetworkHeldTheSettleTime() {
        assertEquals(RegimeHold.SETTLE_MS, RegimeHold.settleWaitMs(arrivedMs = 1_000L, nowMs = 1_000L))
        assertEquals(1_500L, RegimeHold.settleWaitMs(arrivedMs = 1_000L, nowMs = 2_000L))
        assertEquals(0L, RegimeHold.settleWaitMs(arrivedMs = 1_000L, nowMs = 1_000L + RegimeHold.SETTLE_MS))
        assertEquals(0L, RegimeHold.settleWaitMs(arrivedMs = 1_000L, nowMs = 60_000L))
    }

    @Test
    fun theCapIsOneCheckLongAndLongerThanTheSettleTime() {
        assertTrue(RegimeHold.MAX_MS >= NetworkProber.DEADLINE_MS)
        assertTrue(RegimeHold.MAX_MS > RegimeHold.SETTLE_MS)
    }

    @Test
    fun duringAHoldTheStoredResultCountsInAnyNetwork() {
        val whitelistInWifi = RegimeRecord(Regime.WHITELIST, wifi)
        assertTrue(RegimeHold.whitelistRules(whitelistInWifi, held = true, network = null))
        assertFalse(RegimeHold.whitelistRules(RegimeRecord(Regime.NORMAL, wifi), held = true, network = null))
        assertFalse(RegimeHold.whitelistRules(RegimeRecord(null, cell), held = true, network = null))
        assertFalse(RegimeHold.whitelistRules(null, held = true, network = null))
    }

    @Test
    fun withoutAHoldTheStoredResultCountsOnlyInItsNetwork() {
        val whitelistInWifi = RegimeRecord(Regime.WHITELIST, wifi)
        assertTrue(RegimeHold.whitelistRules(whitelistInWifi, held = false, network = wifi))
        assertFalse(RegimeHold.whitelistRules(whitelistInWifi, held = false, network = cell))
        assertFalse(RegimeHold.whitelistRules(whitelistInWifi, held = false, network = null))
    }
}
