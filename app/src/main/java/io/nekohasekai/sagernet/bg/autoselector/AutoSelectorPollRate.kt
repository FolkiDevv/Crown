package io.nekohasekai.sagernet.bg.autoselector

/**
 * Crown (touch point 38): how often AutoSelectorRuntime's monitor reads the core (AutoSelectorMonitor::Loop). Every
 * [FAST_MS] only while someone looks at the status or it moves fast: the screen is on and a screen of the app is in
 * front or the status screen is open, a start, a rebuild or an action was less than [BUSY_WINDOW_MS] ago, the core has
 * not finished its first probes, or an exhausted pool is in its grace. Else every [SLOW_MS], as with the screen off.
 * Pure Kotlin, covered by JVM unit tests.
 */
object AutoSelectorPollRate {

    const val FAST_MS = 2000L
    const val SLOW_MS = 10_000L

    /** After a start, a rebuild or an action ([AutoSelectorRuntime] kick) the status is read fast this long. */
    const val BUSY_WINDOW_MS = 30_000L

    /**
     * [watched]: a screen of the app is in front or the status screen is open; [corePhase] of the last sample, null
     * before the first one; [exhausting]: every member failed and the exhausted-pool grace runs.
     */
    fun intervalMs(
        screenOn: Boolean,
        watched: Boolean,
        nowMs: Long,
        busyUntilMs: Long,
        corePhase: String?,
        exhausting: Boolean,
    ): Long = when {
        !screenOn -> SLOW_MS
        watched || nowMs < busyUntilMs || exhausting -> FAST_MS
        corePhase == null || corePhase == "starting" || corePhase == "probing" -> FAST_MS
        else -> SLOW_MS
    }
}
