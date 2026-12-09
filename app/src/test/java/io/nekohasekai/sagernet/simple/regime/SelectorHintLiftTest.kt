package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import io.nekohasekai.sagernet.simple.regime.SelectorHint.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #120: the hint that whitelists ended, the shorter wait after an ordinary network, and the in-memory answer. */
class SelectorHintLiftTest {

    private val auto = 10L
    private val autoWhitelist = 11L

    /** «Авто» back on an ordinary server of its first tier, after a full round. */
    private val firstTier = AutoSelectorStatus(
        phase = AutoSelectorStatus.PHASE_RUNNING,
        selectorId = auto,
        corePhase = "ready",
        membersTotal = 4,
        membersProbed = 4,
        membersAlive = 3,
        roundsCompleted = 2,
        selectedPriority = 0,
    )
    private val secondTier = firstTier.copy(membersAlive = 1, selectedPriority = 1)
    private val noneAlive = firstTier.copy(membersAlive = 0, selectedPriority = -1)

    /** Whitelists found in this Wi-Fi network, the last check a minute ago. */
    private fun input(status: AutoSelectorStatus = firstTier) = SelectorHint.Input(
        status = status,
        autoId = auto,
        autoWhitelistId = autoWhitelist,
        mode = TrafficMode.AUTO,
        hasNetwork = true,
        cellular = false,
        screenOn = true,
        whitelistsDetected = true,
        checkRunning = false,
        nowMs = 1_000_000L,
        lastCheckMs = 1_000_000L - SelectorHint.MIN_INTERVAL_MS,
        hintsInRow = 0,
    )

    @Test
    fun firstTierSignalsTheWayBack() {
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.signal(firstTier))
        assertNull(SelectorHint.signal(firstTier.copy(pinnedId = 42L)))
        assertNull(SelectorHint.signal(firstTier.copy(roundsCompleted = 0)))
        assertNull(SelectorHint.signal(firstTier.copy(selectedPriority = -1)))
    }

    @Test
    fun backOnAnOrdinaryServerWithWhitelistsFoundChecksInWifiAndMobile() {
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.decide(input()))
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.decide(input().copy(cellular = true)))
    }

    @Test
    fun noWayBackWithoutWhitelistsFound() {
        assertNull(SelectorHint.decide(input().copy(whitelistsDetected = false)))
        assertNull(SelectorHint.decide(input().copy(whitelistsDetected = false, normalDetected = true)))
    }

    @Test
    fun noWayBackWhenPinnedBeforeTheFirstRoundOrForAutoWhitelist() {
        assertNull(SelectorHint.decide(input(firstTier.copy(pinnedId = 42L))))
        assertNull(SelectorHint.decide(input(firstTier.copy(roundsCompleted = 0))))
        assertNull(SelectorHint.decide(input(firstTier.copy(selectorId = autoWhitelist))))
        assertNull(SelectorHint.decide(input(firstTier.copy(selectorId = 99L))))
    }

    @Test
    fun wayBackOnlyInAutoWithTheScreenOnAndNoCheckRunning() {
        assertNull(SelectorHint.decide(input().copy(mode = TrafficMode.SMART)))
        assertNull(SelectorHint.decide(input().copy(screenOn = false)))
        assertNull(SelectorHint.decide(input().copy(checkRunning = true)))
        assertNull(SelectorHint.decide(input().copy(hasNetwork = false)))
    }

    @Test
    fun wayBackWaitsAMinuteAndStopsAfterTheLimit() {
        val now = input().nowMs
        assertNull(SelectorHint.decide(input().copy(lastCheckMs = now - SelectorHint.MIN_INTERVAL_MS + 1)))
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.decide(input().copy(lastCheckMs = null)))
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.decide(input().copy(hintsInRow = SelectorHint.MAX_IN_ROW - 1)))
        assertNull(SelectorHint.decide(input().copy(hintsInRow = SelectorHint.MAX_IN_ROW)))
    }

    @Test
    fun theOtherHintsStayMobileOnly() {
        val ordinary = input().copy(whitelistsDetected = false)
        assertNull(SelectorHint.decide(ordinary.copy(status = secondTier)))
        assertNull(SelectorHint.decide(ordinary.copy(status = noneAlive)))
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(ordinary.copy(status = secondTier, cellular = true)))
    }

    @Test
    fun afterAnOrdinaryNetworkAHintAtWhitelistsWaitsFifteenSeconds() {
        val now = input().nowMs
        val normal = input().copy(cellular = true, whitelistsDetected = false, normalDetected = true)
        val soon = now - SelectorHint.MIN_INTERVAL_AFTER_NORMAL_MS
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(normal.copy(status = secondTier, lastCheckMs = soon)))
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(normal.copy(status = noneAlive, lastCheckMs = soon)))
        assertNull(SelectorHint.decide(normal.copy(status = secondTier, lastCheckMs = soon + 1)))
        // Without an ordinary network found here the minute holds.
        val unknown = normal.copy(normalDetected = false)
        assertNull(SelectorHint.decide(unknown.copy(status = secondTier, lastCheckMs = soon)))
        assertNull(SelectorHint.decide(unknown.copy(status = noneAlive, lastCheckMs = now - SelectorHint.MIN_INTERVAL_MS + 1)))
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(unknown.copy(status = secondTier, lastCheckMs = now - SelectorHint.MIN_INTERVAL_MS)))
    }

    @Test
    fun aResultInMemoryAnswersTheHintWithoutTheDatabase() {
        assertTrue(SelectorHint.answered(Reason.WHITELIST_TIER, Regime.WHITELIST))
        assertTrue(SelectorHint.answered(Reason.ORDINARY_TIER, Regime.NORMAL))
        assertFalse(SelectorHint.answered(Reason.WHITELIST_TIER, Regime.NORMAL))
        assertFalse(SelectorHint.answered(Reason.ORDINARY_TIER, Regime.WHITELIST))
        // No internet stores nothing: the result in force is the database's.
        assertFalse(SelectorHint.answered(Reason.ORDINARY_TIER, Regime.NO_INTERNET))
        assertFalse(SelectorHint.answered(Reason.WHITELIST_TIER, Regime.NO_INTERNET))
        assertFalse(SelectorHint.answered(Reason.ORDINARY_TIER, null))
        assertFalse(SelectorHint.answered(Reason.NONE_ALIVE, Regime.WHITELIST))
    }
}
