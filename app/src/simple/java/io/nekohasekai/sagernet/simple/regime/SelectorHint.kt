package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.simple.modes.TrafficMode

/**
 * Whether the running managed auto-selector hints that the mobile network turned whitelists on without a network change
 * (traffic-modes "Моменты проверки белых списков"), so NetworkRegimeWatcher checks the network now instead of at the next
 * 15-minute timer. The core learns it first: none of its servers answers any more, or «Авто» fell back to its second
 * tier, the servers for whitelists. Pure Kotlin, covered by JVM unit tests.
 */
object SelectorHint {

    /** One check on a hint at most this often after the last check of any reason. */
    const val MIN_INTERVAL_MS = 60_000L

    /** Hint checks in one network that may end with the same result in a row; a dead server must not loop them. */
    const val MAX_IN_ROW = 3

    enum class Reason(val text: String) {
        NONE_ALIVE("no server of the auto-selector answers"),
        WHITELIST_TIER("«Авто» chose a server for whitelists"),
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
        // A pin is the user's choice, not a fallback.
        if (status.pinnedId <= 0L && status.selectedPriority >= 1) return Reason.WHITELIST_TIER
        return null
    }

    /** The reason to check the network now, null when no check is due. */
    fun decide(input: Input): Reason? {
        with(input) {
            if (mode != TrafficMode.AUTO || !hasNetwork || !cellular || !screenOn || checkRunning) return null
            if (lastCheckMs != null && nowMs - lastCheckMs < MIN_INTERVAL_MS) return null
            if (hintsInRow >= MAX_IN_ROW) return null
            val id = status.selectorId
            if (id <= 0L || (id != autoId && id != autoWhitelistId)) return null
            return when (signal(status)) {
                null -> null
                Reason.NONE_ALIVE -> Reason.NONE_ALIVE
                // Only «Авто» has the servers for whitelists in its second tier («Авто · белые списки» the ordinary ones).
                Reason.WHITELIST_TIER -> Reason.WHITELIST_TIER.takeIf { id == autoId && !whitelistsDetected }
            }
        }
    }
}
