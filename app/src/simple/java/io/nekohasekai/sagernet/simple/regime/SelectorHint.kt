package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.simple.modes.TrafficMode

/**
 * Whether the running managed auto-selector hints that the network turned whitelists on, or off, without a network
 * change (traffic-modes "Моменты проверки белых списков"), so NetworkRegimeWatcher checks the network now instead of at
 * the next 15-minute timer (in Wi-Fi: instead of never). The core learns it first: in a mobile network none of its
 * servers answers any more; in any network «Авто» fell back to its second tier, the servers for whitelists, or, with
 * whitelists found there, went back to an ordinary server of its first tier by itself. The fall back hints in Wi-Fi
 * too: whitelists reach a Wi-Fi network as well (a router or a phone that shares a mobile network). Same rules as
 * CrownDesktop core/crown/regime/hint.go. Pure Kotlin, covered by JVM unit tests.
 */
object SelectorHint {

    /** One check on a hint at most this often after the last check of any reason. */
    const val MIN_INTERVAL_MS = 60_000L

    /**
     * A hint at whitelists after a result of an ordinary network here may come this soon instead: whitelists that turn
     * on right after a check must not wait out the minute while «Авто» already runs on its servers for them.
     */
    const val MIN_INTERVAL_AFTER_NORMAL_MS = 15_000L

    /**
     * Hint checks in one network that may end with the same result in a row; a dead server must not loop them. A move
     * of «Авто» to the other tier ([tierChanged]) starts the count again: ordinary servers that keep failing and coming
     * back get a check on each fall back, still no more often than the intervals above.
     */
    const val MAX_IN_ROW = 3

    enum class Reason(val text: String) {
        NONE_ALIVE("no server of the auto-selector answers"),
        WHITELIST_TIER("«Авто» chose a server for whitelists"),
        ORDINARY_TIER("«Авто» returned to an ordinary server"),
    }

    /** The state the watcher reads; [status] comes from AutoSelectorRuntime in `:bg`. */
    data class Input(
        val status: AutoSelectorStatus,
        /** The managed «Авто» and «Авто · белые списки» selectors (TrafficModes.managedIds), 0 = none. */
        val autoId: Long,
        val autoWhitelistId: Long,
        /** null while the user never chose a mode. */
        val mode: TrafficMode?,
        val hasNetwork: Boolean,
        val cellular: Boolean,
        val screenOn: Boolean,
        /** The stored result says whitelists in this very network. */
        val whitelistsDetected: Boolean,
        /** A check runs now; a hint must not cancel it. */
        val checkRunning: Boolean,
        /** Monotonic ms now and at the start of the last check of any reason, null when none ran in this session. */
        val nowMs: Long,
        val lastCheckMs: Long?,
        /** Hint checks in this network since its stored result last changed. */
        val hintsInRow: Int,
        /** The stored result says an ordinary network (no whitelists) in this very network. */
        val normalDetected: Boolean = false,
        /** Monotonic ms of the last [returned] in this network, null when none was seen in this session. */
        val returnedMs: Long? = null,
    )

    /**
     * What a running selector's state alone says, whichever selector it is: the watcher reads nothing else (no database)
     * while this is null. [decide] then keeps only the managed ones.
     */
    fun signal(status: AutoSelectorStatus): Reason? {
        if (status.phase != AutoSelectorStatus.PHASE_RUNNING) return null
        // Until a round ends the core has not heard from every server; a suspended core thinks the network is down.
        if (status.suspended || status.corePhase == "starting" || status.roundsCompleted <= 0) return null
        if (status.membersProbed > 0 && status.membersAlive == 0) return Reason.NONE_ALIVE
        // A pin is the user's choice, not a fallback or a way back.
        if (status.pinnedId > 0L) return null
        if (status.selectedPriority >= 1) return Reason.WHITELIST_TIER
        if (status.selectedPriority == 0) return Reason.ORDINARY_TIER
        return null
    }

    /** A tier signal ([Reason.WHITELIST_TIER] or [Reason.ORDINARY_TIER]) of a selector the watcher saw in a network. */
    data class TierSeen(val network: Long, val selectorId: Long, val reason: Reason)

    /**
     * Whether «Авто» came back to an ordinary server: the last tier signal seen ([last]) was [Reason.WHITELIST_TIER] of
     * the same selector in the same network, and [now] is [Reason.ORDINARY_TIER]. Only such a return hints that
     * whitelists ended: «Авто» still on an ordinary server it never left (whitelists found before the core noticed
     * them) says nothing, and a check on it would only spend [MAX_IN_ROW].
     */
    fun returned(last: TierSeen?, now: TierSeen): Boolean =
        now.reason == Reason.ORDINARY_TIER && last == now.copy(reason = Reason.WHITELIST_TIER)

    /**
     * Whether «Авто» moved to the other tier: the last tier signal seen ([last], null = none) was the other one, of the
     * same selector in the same network. A move is a new event, and the hint checks it asks for do not count those of
     * the tier before ([MAX_IN_ROW]): one fall back in an ordinary network, which its checks find ordinary, must not
     * leave the whitelists that come later without a check.
     */
    fun tierChanged(last: TierSeen?, now: TierSeen): Boolean =
        last != null && last.network == now.network && last.selectorId == now.selectorId && last.reason != now.reason

    /**
     * Whether the result of this run in force in this network ([regime], null = none known) already answers [reason],
     * so the watcher drops it before it reads the database: whitelists are found already, or an ordinary network is.
     */
    fun answered(reason: Reason, regime: Regime?): Boolean = when (reason) {
        Reason.NONE_ALIVE -> false
        Reason.WHITELIST_TIER -> regime == Regime.WHITELIST
        Reason.ORDINARY_TIER -> regime == Regime.NORMAL
    }

    /** The reason to check the network now, null when no check is due. */
    fun decide(input: Input): Reason? {
        with(input) {
            if (mode != TrafficMode.AUTO || !hasNetwork || !screenOn || checkRunning) return null
            if (hintsInRow >= MAX_IN_ROW) return null
            val id = status.selectorId
            if (id <= 0L || (id != autoId && id != autoWhitelistId)) return null
            val reason = when (signal(status)) {
                null -> null
                Reason.NONE_ALIVE -> Reason.NONE_ALIVE.takeIf { cellular }
                // Only «Авто» has the servers for whitelists in its second tier («Авто · белые списки» the ordinary ones).
                // In any network: whitelists in Wi-Fi would otherwise keep «Умный» on a server for whitelists.
                Reason.WHITELIST_TIER -> Reason.WHITELIST_TIER.takeIf { id == autoId && !whitelistsDetected }
                // Whitelists let no ordinary server answer, so «Авто» back on one says they ended. In any network: in
                // Wi-Fi no timer checks again. Once per return that came after the last check.
                Reason.ORDINARY_TIER -> Reason.ORDINARY_TIER.takeIf {
                    id == autoId && whitelistsDetected && returnedMs != null && (lastCheckMs == null || returnedMs > lastCheckMs)
                }
            } ?: return null
            val interval = if (normalDetected && reason != Reason.ORDINARY_TIER) MIN_INTERVAL_AFTER_NORMAL_MS else MIN_INTERVAL_MS
            if (lastCheckMs != null && nowMs - lastCheckMs < interval) return null
            return reason
        }
    }
}
