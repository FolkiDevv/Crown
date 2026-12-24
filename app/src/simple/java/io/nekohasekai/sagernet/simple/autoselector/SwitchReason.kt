package io.nekohasekai.sagernet.simple.autoselector

import androidx.annotation.StringRes
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus

/** Why «Авто» is on the server it runs, for the server card (ADR 0014): said for a while after the switch. */
object SwitchReason {

    /** How long after a switch its reason is of interest. */
    const val SHOWN_MS = 15 * 60_000L

    /** How much longer the reason of [status] is to be shown at [nowMs] (unix ms), 0 when there is none to show. */
    fun leftMs(status: AutoSelectorStatus, nowMs: Long): Long {
        // With a server pinned by hand the reason is of the one «Авто» would run; with every server failing, of no use.
        if (!status.learning || status.phase != AutoSelectorStatus.PHASE_RUNNING || status.pinnedId > 0L) return 0L
        if (status.lastSwitchMs <= 0L || status.exhaustedSinceMs > 0L || textOf(status.lastSwitchReason) == null) return 0L
        val left = status.lastSwitchMs + SHOWN_MS - nowMs
        // More than the whole time is left of a switch in the future: the clock was set back.
        return if (left in 1..SHOWN_MS) left else 0L
    }

    /** The reason to show now, null for none. */
    @StringRes
    fun of(status: AutoSelectorStatus, nowMs: Long): Int? =
        if (leftMs(status, nowMs) > 0L) textOf(status.lastSwitchReason) else null

    /** The core's `selector.Reason`; null for one this version does not know. */
    @StringRes
    private fun textOf(reason: String): Int? = when (reason) {
        "failover" -> R.string.simple_switch_failover
        "stalls" -> R.string.simple_switch_stalls
        "better" -> R.string.simple_switch_better
        "faster" -> R.string.simple_switch_faster
        "steadier" -> R.string.simple_switch_steadier
        "known" -> R.string.simple_switch_known
        "up", "failback" -> R.string.simple_switch_suits
        else -> null
    }
}
