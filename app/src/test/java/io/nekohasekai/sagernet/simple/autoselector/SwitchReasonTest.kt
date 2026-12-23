package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** What the server card says of the last switch of «Авто» (ADR 0014). */
class SwitchReasonTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val running = AutoSelectorStatus(
        phase = AutoSelectorStatus.PHASE_RUNNING, selectorId = 5, selectedId = 7, learning = true,
        lastSwitchMs = now - minute, lastSwitchReason = "stalls",
    )

    @Test
    fun aSwitchIsExplainedForAWhile() {
        assertEquals(R.string.simple_switch_stalls, SwitchReason.of(running, now))
        assertEquals(14 * minute, SwitchReason.leftMs(running, now))
        assertEquals(1L, SwitchReason.leftMs(running, now + 14 * minute - 1))
        assertNull(SwitchReason.of(running, now + 14 * minute))
    }

    /** The core's reasons (core/crown/selector/io.go of CrownDesktop); a new one says nothing until it has a text. */
    @Test
    fun everyReasonOfTheCoreHasAText() {
        for (reason in listOf("failover", "stalls", "better", "faster", "steadier", "known", "up", "failback")) {
            assertNotNull(reason, SwitchReason.of(running.copy(lastSwitchReason = reason), now))
        }
        assertNull(SwitchReason.of(running.copy(lastSwitchReason = ""), now))
        assertNull(SwitchReason.of(running.copy(lastSwitchReason = "one of a later core"), now))
    }

    @Test
    fun nothingIsSaidWhereTheReasonIsNotOfTheServerShown() {
        for (status in listOf(
            running.copy(learning = false),
            running.copy(pinnedId = 7),
            running.copy(exhaustedSinceMs = now),
            running.copy(phase = AutoSelectorStatus.PHASE_MEASURING),
            running.copy(lastSwitchMs = 0),
            AutoSelectorStatus.IDLE,
        )) assertNull(status.toString(), SwitchReason.of(status, now))
    }

    /** The clock was set back: a switch of the future is not shown until then. */
    @Test
    fun aSwitchInTheFutureIsNotShown() {
        assertNull(SwitchReason.of(running.copy(lastSwitchMs = now + minute), now))
    }

    @Test
    fun theStatusCarriesWhetherTheCoreLearns() {
        assertEquals(running, AutoSelectorStatus.parse(running.toJson()))
        assertEquals(false, AutoSelectorStatus.parse("""{"phase":"running"}""").learning)
    }
}
