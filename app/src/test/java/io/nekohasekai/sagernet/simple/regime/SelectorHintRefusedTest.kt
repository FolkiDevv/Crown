package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The watcher's poll drops a hint before it reads the database ([SelectorHint.refused]) or asks the system whether the
 * network is mobile (a refusal as if mobile): both must only skip what [SelectorHint.decide] refuses anyway.
 */
class SelectorHintRefusedTest {

    private val auto = 10L
    private val now = 1_000_000L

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
    private val statuses = listOf(
        healthy,
        healthy.copy(membersAlive = 0, selectedPriority = -1),
        healthy.copy(membersAlive = 1, selectedPriority = 1),
    )
    private val lastChecks = listOf(null, now - 1, now - 14_999, now - 15_000, now - 59_999, now - 60_000, now - 600_000)

    /** Every combination of what the database, the system and memory may say. */
    private fun inputs(): Sequence<SelectorHint.Input> = sequence {
        for (status in statuses) for (cellular in listOf(false, true)) for (whitelists in listOf(false, true))
            for (normal in listOf(false, true)) for (running in listOf(false, true)) for (hints in 0..4)
                for (last in lastChecks) for (returned in listOf(null, now - 30_000L, now - 1L))
                    yield(
                        SelectorHint.Input(
                            status = status, autoId = auto, autoWhitelistId = 11L, mode = TrafficMode.AUTO,
                            hasNetwork = true, cellular = cellular, screenOn = true, whitelistsDetected = whitelists,
                            checkRunning = running, nowMs = now, lastCheckMs = last, hintsInRow = hints,
                            normalDetected = normal, returnedMs = returned,
                        )
                    )
    }

    @Test
    fun aRefusalInMemoryIsARefusalOfDecide() {
        var refusedSome = 0
        for (input in inputs()) {
            if (SelectorHint.refused(input.checkRunning, input.hintsInRow, input.nowMs, input.lastCheckMs)) {
                refusedSome++
                assertNull(input.toString(), SelectorHint.decide(input))
            }
        }
        assertTrue(refusedSome > 0)
    }

    @Test
    fun aMobileNetworkOnlyAddsReasons() {
        for (input in inputs()) {
            if (SelectorHint.decide(input.copy(cellular = false)) != null) {
                assertNotNull(input.toString(), SelectorHint.decide(input.copy(cellular = true)))
            }
        }
    }

    @Test
    fun refusedCases() {
        assertTrue(SelectorHint.refused(checkRunning = true, hintsInRow = 0, nowMs = now, lastCheckMs = null))
        assertTrue(SelectorHint.refused(false, SelectorHint.MAX_IN_ROW, now, null))
        assertTrue(SelectorHint.refused(false, 0, now, now - SelectorHint.MIN_INTERVAL_AFTER_NORMAL_MS + 1))
        assertFalse(SelectorHint.refused(false, 0, now, now - SelectorHint.MIN_INTERVAL_AFTER_NORMAL_MS))
        assertFalse(SelectorHint.refused(false, SelectorHint.MAX_IN_ROW - 1, now, null))
    }
}
