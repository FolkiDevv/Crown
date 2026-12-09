package io.nekohasekai.sagernet.bg.autoselector

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorPollRate.FAST_MS
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorPollRate.SLOW_MS
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSelectorPollRateTest {

    private fun rate(
        screenOn: Boolean = true,
        watched: Boolean = false,
        nowMs: Long = 100_000L,
        busyUntilMs: Long = 0L,
        corePhase: String? = "ready",
        exhausting: Boolean = false,
    ) = AutoSelectorPollRate.intervalMs(screenOn, watched, nowMs, busyUntilMs, corePhase, exhausting)

    @Test
    fun `screen on with another app in front reads slowly`() = assertEquals(SLOW_MS, rate())

    @Test
    fun `the app in front or the status screen open reads fast`() = assertEquals(FAST_MS, rate(watched = true))

    @Test
    fun `screen off reads slowly even when watched or busy`() {
        assertEquals(SLOW_MS, rate(screenOn = false, watched = true))
        assertEquals(SLOW_MS, rate(screenOn = false, busyUntilMs = 200_000L, corePhase = "starting", exhausting = true))
    }

    @Test
    fun `a start, rebuild or action reads fast for its window`() {
        assertEquals(FAST_MS, rate(nowMs = 100_000L, busyUntilMs = 100_001L))
        assertEquals(SLOW_MS, rate(nowMs = 100_001L, busyUntilMs = 100_001L))
    }

    @Test
    fun `the core before its first probes end reads fast`() {
        assertEquals(FAST_MS, rate(corePhase = null))
        assertEquals(FAST_MS, rate(corePhase = "starting"))
        assertEquals(FAST_MS, rate(corePhase = "probing"))
        assertEquals(SLOW_MS, rate(corePhase = "suspended"))
    }

    @Test
    fun `the exhausted-pool grace reads fast`() = assertEquals(FAST_MS, rate(exhausting = true))
}
