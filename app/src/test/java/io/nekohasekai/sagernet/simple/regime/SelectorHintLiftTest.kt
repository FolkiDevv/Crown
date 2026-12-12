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
        // «Авто» came back from a server for whitelists a moment ago, after the last check.
        returnedMs = 1_000_000L - 1_000L,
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

    /** No server answering stays a hint of a mobile network only. */
    @Test
    fun noneAliveStaysMobileOnly() {
        val ordinary = input().copy(whitelistsDetected = false)
        assertNull(SelectorHint.decide(ordinary.copy(status = noneAlive)))
        assertEquals(Reason.NONE_ALIVE, SelectorHint.decide(ordinary.copy(status = noneAlive, cellular = true)))
    }

    /**
     * Crown 1.0.0-pre.16 on Wi-Fi: «Авто» fell back to a server for whitelists seconds after whitelists came, and the
     * routing stayed «Умный», since only a mobile network asked for a check on it. The fall back hints in any network.
     */
    @Test
    fun fallBackToTheWhitelistTierHintsInWifi() {
        val wifi = input().copy(whitelistsDetected = false, status = secondTier)
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(wifi))
        assertEquals(Reason.WHITELIST_TIER, SelectorHint.decide(wifi.copy(cellular = true)))
        // Found already, nothing to check.
        assertNull(SelectorHint.decide(wifi.copy(whitelistsDetected = true)))
    }

    @Test
    fun aMoveToTheOtherTierOfTheSameSelectorInTheSameNetworkStartsTheCountAgain() {
        val net = 5L
        fun seen(network: Long, id: Long, reason: Reason) = SelectorHint.TierSeen(network, id, reason)
        val up = seen(net, auto, Reason.WHITELIST_TIER)
        assertFalse(SelectorHint.tierChanged(null, up))
        assertTrue(SelectorHint.tierChanged(seen(net, auto, Reason.ORDINARY_TIER), up))
        assertTrue(SelectorHint.tierChanged(up, seen(net, auto, Reason.ORDINARY_TIER)))
        assertFalse(SelectorHint.tierChanged(up, up))
        assertFalse(SelectorHint.tierChanged(seen(6L, auto, Reason.ORDINARY_TIER), up))
        assertFalse(SelectorHint.tierChanged(seen(net, autoWhitelist, Reason.ORDINARY_TIER), up))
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
    fun anOrdinaryServerNeverLeftAsksNothing() {
        // Whitelists found while «Авто» still ran on an ordinary server: no return, no check, no hint spent.
        assertNull(SelectorHint.decide(input().copy(returnedMs = null)))
        assertNull(SelectorHint.decide(input().copy(returnedMs = null, lastCheckMs = null)))
        // A return before any check of this session counts.
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.decide(input().copy(returnedMs = 1L, lastCheckMs = null)))
    }

    @Test
    fun oneCheckPerReturnAfterTheLastCheck() {
        val now = input().nowMs
        // The return came before the last check: that check already saw it.
        assertNull(SelectorHint.decide(input().copy(returnedMs = now - SelectorHint.MIN_INTERVAL_MS - 1)))
        assertNull(SelectorHint.decide(input().copy(returnedMs = now - SelectorHint.MIN_INTERVAL_MS)))
        // A return right after a check waits out the minute, then checks.
        val early = input().copy(lastCheckMs = now - 10_000L, returnedMs = now - 5_000L)
        assertNull(SelectorHint.decide(early))
        assertEquals(Reason.ORDINARY_TIER, SelectorHint.decide(early.copy(nowMs = now + 50_000L)))
    }

    @Test
    fun onlyAReturnOfTheSameSelectorInTheSameNetworkFromTheServersForWhitelistsCounts() {
        val net = 5L
        val back = SelectorHint.TierSeen(net, auto, Reason.ORDINARY_TIER)
        assertTrue(SelectorHint.returned(SelectorHint.TierSeen(net, auto, Reason.WHITELIST_TIER), back))
        assertFalse(SelectorHint.returned(null, back))
        assertFalse(SelectorHint.returned(back, back))
        assertFalse(SelectorHint.returned(SelectorHint.TierSeen(net, 99L, Reason.WHITELIST_TIER), back))
        assertFalse(SelectorHint.returned(SelectorHint.TierSeen(6L, auto, Reason.WHITELIST_TIER), back))
        val up = SelectorHint.TierSeen(net, auto, Reason.WHITELIST_TIER)
        assertFalse(SelectorHint.returned(back, up))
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
