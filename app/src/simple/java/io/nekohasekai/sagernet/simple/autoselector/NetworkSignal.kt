package io.nekohasekai.sagernet.simple.autoselector

/**
 * What the core's own auto-select (`crown-auto-selector`, Crown#153) hears from Android, apart from Android so that
 * JVM tests cover it; [CoreNetworkSignal] feeds it.
 *
 * - [network]: the physical default network's handle (`Network.getNetworkHandle()`, 0 when there is none) goes to the
 *   core on every change. The core tells a loss, the same network back and another network apart by the handles. The
 *   first report installs the core's network source: until then the selectors take sing-box's interface updates.
 * - [asleep] / [awake]: the device slept. Go's clock stops in deep sleep, so after a long one the core's results look
 *   fresh while they are not: once the device has spent [wokeAfterSleepMs] or more in deep sleep since the last mark,
 *   the screen coming on or Doze ending tells the core that the device woke, and every server is checked again. A
 *   shorter nap keeps the results: a full recheck on each unlock would cost more than it tells.
 *
 * Deep sleep is measured as `elapsedRealtime - uptimeMillis` (the first runs through deep sleep, the second does not).
 */
internal class NetworkSignal(
    private val core: Core,
    private val wokeAfterSleepMs: Long,
    sleptMs: Long,
) {
    interface Core {
        fun setDefaultNetwork(handle: Long)
        fun deviceWoke()
    }

    private var reported: Long? = null
    private var sleepMark = sleptMs

    /** The physical default network is now [handle] (0: none). Sent only when it changed. */
    @Synchronized
    fun network(handle: Long) {
        if (reported == handle) return
        reported = handle
        core.setDefaultNetwork(handle)
    }

    /** The screen went off; [sleptMs] is the deep sleep since boot. */
    @Synchronized
    fun asleep(sleptMs: Long) {
        sleepMark = sleptMs
    }

    /**
     * The screen came on or Doze ended; [sleptMs] is the deep sleep since boot. Returns how long the device slept
     * since the last mark when the core was told it woke, null otherwise.
     */
    @Synchronized
    fun awake(sleptMs: Long): Long? {
        val slept = sleptMs - sleepMark
        sleepMark = sleptMs
        // Before the first report the core has no source to tell.
        if (slept < wokeAfterSleepMs || reported == null) return null
        core.deviceWoke()
        return slept
    }

    companion object {
        /** Deep sleep after which the results before it count as stale. */
        const val WOKE_AFTER_SLEEP_MS = 5 * 60 * 1000L
    }
}
