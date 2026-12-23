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
 *   The first network of the process waits for nothing ([waitMs]): no selector listens yet, and one that starts before
 *   the first report has no source, so no name of its network and no word of a loss, for as long as it runs. The start
 *   of a box waits for that report, and with no network at all makes it itself ([none]).
 * - [asleep] / [awake]: the device slept. Go's clock stops in deep sleep, so after a long one the core's results look
 *   fresh while they are not: once the device has spent [wokeAfterSleepMs] or more in deep sleep since the last mark,
 *   the screen coming on or Doze ending tells the core that the device woke, and every server is checked again. A
 *   shorter nap keeps the results: a full recheck on each unlock would cost more than it tells.
 * - The network's name ([NetworkPlace]) goes with it, for what «Авто» remembers (ADR 0014): Android keeps the handle of
 *   a network only while it lasts. A network often gets the address it is told by a moment after it came, so the name
 *   is looked at again ([NAME_AGAIN_MS]), and a better one goes to the core without a word of another network.
 *
 * Deep sleep is measured as `elapsedRealtime - uptimeMillis` (the first runs through deep sleep, the second does not).
 */
internal class NetworkSignal(
    private val core: Core,
    private val wokeAfterSleepMs: Long,
    sleptMs: Long,
) {
    interface Core {
        fun setDefaultNetwork(handle: Long, place: String)
        fun deviceWoke()
    }

    /** The default network as Android named it last (0: none, null: not named yet). */
    private var current: Long? = null
    private var reported: Long? = null
    private var reportedPlace = ""
    private var sleepMark = sleptMs

    /** Grows each time Android names another network: a wait begun under an earlier one is over. */
    private var generation = 0L

    /**
     * Android's default network is now [handle] (0: none). A loss goes to the core at once. Returns the generation to
     * hand [readyWaitOver] when the network is another one, null when Android named the same one again.
     */
    @Synchronized
    fun default(handle: Long): Long? {
        if (handle == current) return null
        current = handle
        generation++
        if (handle == 0L) report(0L, "")
        return generation
    }

    /** How long the network Android named now waits for a box to take it: see the first network above. */
    @Synchronized
    fun waitMs(): Long = if (reported == null) 0L else READY_WAIT_MS

    /** A box is about to start and the device has no network: a report too, unless Android has named one meanwhile. */
    @Synchronized
    fun none() {
        if (current == null) default(0L)
    }

    /** The generation to hand a later [interfaceReady] when [handle] is Android's network now, null otherwise. */
    @Synchronized
    fun generationOf(handle: Long): Long? = if (handle == current) generation else null

    /**
     * A box's sing-box now dials through the interface of network [handle]. [since]: the generation when it switched,
     * if Android had named the network by then; a network that went away and came back since waits for a new switch.
     * [place]: the network's name as far as it is known now. True when the core had not heard of the network before.
     */
    @Synchronized
    fun interfaceReady(handle: Long, since: Long? = null, place: String = ""): Boolean {
        if (since != null && since != generation) return false
        return handle != 0L && handle == current && report(handle, place)
    }

    /** [READY_WAIT_MS] passed since Android named network [handle] as [since]: it goes even if no box took it. */
    @Synchronized
    fun readyWaitOver(handle: Long, since: Long, place: String = "") = interfaceReady(handle, since, place)

    private fun report(handle: Long, place: String): Boolean {
        val arrived = reported != handle
        // A look that finds no name takes nothing away from the one before.
        if (!arrived && (place.isEmpty() || place == reportedPlace)) return false
        reported = handle
        reportedPlace = place
        core.setDefaultNetwork(handle, place)
        return arrived
    }

    /** The screen went off; [sleptMs] is the deep sleep since boot. */
    @Synchronized
    fun asleep(sleptMs: Long) {
        sleepMark = sleptMs
    }

    /**
     * The screen came on or Doze ended; [sleptMs] is the deep sleep since boot. Returns how long the device slept
     * since the last mark (a screen off, or the last wake the core heard) when the core was told it woke, null otherwise.
     */
    @Synchronized
    fun awake(sleptMs: Long): Long? {
        val slept = sleptMs - sleepMark
        // Before the first report the core has no source to tell. Short Doze windows add up until the screen goes off.
        if (slept < wokeAfterSleepMs || reported == null) return null
        sleepMark = sleptMs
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

        /** When the name of a network the core just heard of is looked at again: the core follows it for 10 s. */
        val NAME_AGAIN_MS = listOf(2_000L, 5_000L, 8_000L)
    }
}
