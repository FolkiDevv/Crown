package io.nekohasekai.sagernet.simple.autoselector

/**
 * What the core's own auto-select (`crown-auto-selector`, Crown#153) hears from Android, apart from Android so that
 * JVM tests cover it; [CoreNetworkSignal] feeds it.
 *
 * - The physical default network's handle (`Network.getNetworkHandle()`, 0 when there is none) goes to the core on
 *   every change; the core tells a loss, the same network back and another network apart by the handles. The first
 *   report installs the core's network source: until then the selectors take sing-box's interface updates.
 *   A loss ([default] with 0) goes at once. A network goes once a box's sing-box has switched its default interface to
 *   it ([interfaceReady], [SETTLE_MS] after the switch), or [READY_WAIT_MS] after Android named it when no box did ([readyWaitOver]): on the word
 *   "network changed" the core checks every server at once, and a check that starts before sing-box has the interface
 *   fails at once — the false failures this signal is there to prevent. A box that reports a network Android has
 *   already replaced or lost is not heard.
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

    /** The default network as Android named it last (0: none, null: not named yet). */
    private var current: Long? = null
    private var reported: Long? = null
    private var sleepMark = sleptMs

    /** Android's default network is now [handle] (0: none). A loss goes to the core at once. */
    @Synchronized
    fun default(handle: Long) {
        current = handle
        if (handle == 0L) report(0L)
    }

    /** A box's sing-box now dials through the interface of network [handle]. */
    @Synchronized
    fun interfaceReady(handle: Long) {
        if (handle != 0L && handle == current) report(handle)
    }

    /** [READY_WAIT_MS] passed since Android named network [handle]: it goes to the core even if no box took it. */
    @Synchronized
    fun readyWaitOver(handle: Long) = interfaceReady(handle)

    private fun report(handle: Long) {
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

        /**
         * How long a network Android named waits for a box to take it. A box's monitor takes it within a second
         * (LinkProperties lag, NativeInterface retries 10 times); with no box running nothing checks anyway.
         */
        const val READY_WAIT_MS = 5_000L

        /** How long after a box took the network's interface the core hears of the network: sing-box settles in it. */
        const val SETTLE_MS = 1_000L
    }
}
