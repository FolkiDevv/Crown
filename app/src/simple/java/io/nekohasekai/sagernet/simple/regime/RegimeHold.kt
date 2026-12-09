package io.nekohasekai.sagernet.simple.regime

/**
 * The hold after a physical network change (traffic-modes «Моменты проверки белых списков»): the stored result stays in
 * force until the new network has held [SETTLE_MS] and has a result of its own (a check's, or one remembered in
 * [RecentRegimes]), at most [MAX_MS] from the first change away from the network in force; then the smart rules. A
 * network that comes back while its own result is still in force changes nothing. NetworkRegimeWatcher keeps the
 * state and the timers; the decisions are here. Pure Kotlin, covered by JVM unit tests.
 */
object RegimeHold {

    /** How long a new network must hold before its result (checked or remembered) changes the rules. */
    const val SETTLE_MS = 2_500L

    /**
     * The longest a result of another network stays in force after a change: one check of the new network (its
     * blocked addresses answer only by timeout, NetworkProber.DEADLINE_MS) and a little more.
     */
    const val MAX_MS = 10_000L

    /** What a change to a new physical network (not the first of the run) does. */
    enum class Arrival {
        /** No hold: nothing stored, or the stored result is of this very network. Checked as without a hold. */
        NONE,

        /** A hold begins: the stored result of another network stays in force; the new network is checked. */
        START,

        /** A hold runs on: still not the network whose result is in force; the settle time starts again. */
        CONTINUE,

        /** Back in the network whose result is in force, and this run found it: the hold ends, nothing changes, no check. */
        BACK,

        /** Back in the network whose result is in force, not found in this run yet: the hold ends, it is checked. */
        BACK_CHECK,
    }

    /**
     * A change to [network]: [held] is the network the running hold keeps the result of (null = no hold), [stored] the
     * network of the stored result (null = none stored), [known] what this run's checks found in [network] (null =
     * nothing yet). A hold whose network is not the stored one any more is over: a result of another network was
     * stored while the change came in, and that one is in force.
     */
    fun arrival(network: Long, held: Long?, stored: Long?, known: Regime?): Arrival {
        val holding = held?.takeIf { it == stored }
        return when {
            holding == null && (stored == null || stored == network) -> Arrival.NONE
            holding == null -> Arrival.START
            network != holding -> Arrival.CONTINUE
            known == Regime.NORMAL || known == Regime.WHITELIST -> Arrival.BACK
            else -> Arrival.BACK_CHECK
        }
    }

    /** How long a result of a network that arrived at [arrivedMs] still waits at [nowMs] during a hold. */
    fun settleWaitMs(arrivedMs: Long, nowMs: Long): Long = (arrivedMs + SETTLE_MS - nowMs).coerceAtLeast(0L)

    /**
     * Whether «Авто» routes with the whitelist rules: during a hold ([held]) the [stored] result counts whatever
     * network it is of; otherwise only in its own network, [network] (the physical network now, null = none).
     */
    fun whitelistRules(stored: RegimeRecord?, held: Boolean, network: Long?): Boolean =
        if (held) stored?.regime == Regime.WHITELIST else stored?.whitelistsIn(network) == true
}
