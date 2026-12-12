package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import io.nekohasekai.sagernet.simple.regime.SelectorHint.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectorHintTest {

    private val auto = 10L
    private val autoWhitelist = 11L

    /** «Авто» running on an ordinary server of its first tier, after a full round. */
    private val healthy = AutoSelectorStatus(
        phase = AutoSelectorStatus.PHASE_RUNNING,
        selectorId = auto,
        corePhase = "ready",
        membersTotal = 4,
        membersProbed = 4,
        membersAlive = 3,
        roundsCompleted = 2,
        selectedPriority = 0,
    )
    private val noneAlive = healthy.copy(membersAlive = 0, selectedPriority = -1)
    private val secondTier = healthy.copy(membersAlive = 1, selectedPriority = 1)

    private fun input(status: AutoSelectorStatus = noneAlive) = SelectorHint.Input(
        status = status,
        autoId = auto,
        autoWhitelistId = autoWhitelist,
        mode = TrafficMode.AUTO,
        hasNetwork = true,
        cellular = true,
        screenOn = true,
        whitelistsDetected = false,
        checkRunning = false,
        nowMs = 1_000_000L,
        lastCheckMs = 1_000_000L - SelectorHint.MIN_INTERVAL_MS,
        hintsInRow = 0,
    )

    @Test
    fun noServerAnsweringAsksForACheck() {
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(input(noneAlive)))
    }

    @Test
    fun serverForWhitelistsInAutoAsksForACheck() {
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(input(secondTier)))
    }

    @Test
    fun healthyFirstTierAsksNothing() {
        assertNull(SelectorHint.decide(input(healthy)))
    }

    @Test
    fun serverForWhitelistsOnceWhitelistsAreFoundAsksNothing() {
        assertNull(SelectorHint.decide(input(secondTier).copy(whitelistsDetected = true)))
        // No server answering still counts: the whitelists may have ended, or the servers for them died.
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(input(noneAlive).copy(whitelistsDetected = true)))
    }

    @Test
    fun autoWhitelistCountsOnlyWhenNoServerAnswers() {
        // Its second tier holds the ordinary servers: running on one says nothing about whitelists.
        assertNull(SelectorHint.decide(input(secondTier.copy(selectorId = autoWhitelist))))
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(input(noneAlive.copy(selectorId = autoWhitelist))))
    }

    @Test
    fun otherSelectorsAndNoSelectorAskNothing() {
        assertNull(SelectorHint.decide(input(noneAlive.copy(selectorId = 99L))))
        assertNull(SelectorHint.decide(input(AutoSelectorStatus())))
        assertNull(SelectorHint.decide(input(noneAlive.copy(phase = AutoSelectorStatus.PHASE_MEASURING))))
        assertNull(SelectorHint.decide(input(noneAlive).copy(autoId = 0L, autoWhitelistId = 0L)))
    }

    @Test
    fun suspendedOrNotYetProbedCoreAsksNothing() {
        assertNull(SelectorHint.decide(input(noneAlive.copy(suspended = true))))
        assertNull(SelectorHint.decide(input(noneAlive.copy(corePhase = "starting"))))
        assertNull(SelectorHint.decide(input(noneAlive.copy(roundsCompleted = 0))))
        assertNull(SelectorHint.decide(input(noneAlive.copy(membersProbed = 0))))
    }

    @Test
    fun pinnedServerForWhitelistsAsksNothing() {
        assertNull(SelectorHint.decide(input(secondTier.copy(pinnedId = 42L))))
    }

    @Test
    fun onlyAutoInAMobileNetworkWithTheScreenOn() {
        assertNull(SelectorHint.decide(input().copy(mode = TrafficMode.SMART)))
        assertNull(SelectorHint.decide(input().copy(mode = null)))
        assertNull(SelectorHint.decide(input().copy(hasNetwork = false)))
        assertNull(SelectorHint.decide(input().copy(cellular = false)))
        // A server for whitelists hints in Wi-Fi too; no server answering does not.
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(input(secondTier).copy(cellular = false)))
        assertNull(SelectorHint.decide(input().copy(screenOn = false)))
    }

    @Test
    fun atMostOnceAMinuteAfterAnyCheck() {
        val now = input().nowMs
        assertNull(SelectorHint.decide(input().copy(lastCheckMs = now - SelectorHint.MIN_INTERVAL_MS + 1)))
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(input().copy(lastCheckMs = now - SelectorHint.MIN_INTERVAL_MS)))
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(input().copy(lastCheckMs = null)))
    }

    @Test
    fun aCheckInFlightIsNotCancelled() {
        assertNull(SelectorHint.decide(input().copy(checkRunning = true)))
    }

    @Test
    fun sameResultRepeatsStopAfterTheLimit() {
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(input().copy(hintsInRow = SelectorHint.MAX_IN_ROW - 1)))
        assertNull(SelectorHint.decide(input().copy(hintsInRow = SelectorHint.MAX_IN_ROW)))
    }
}
