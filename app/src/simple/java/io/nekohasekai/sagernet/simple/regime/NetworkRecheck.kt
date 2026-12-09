package io.nekohasekai.sagernet.simple.regime

/**
 * When NetworkRegimeWatcher checks the same network again without a change of network (traffic-modes "Моменты проверки
 * белых списков"): after a check without a verdict (the network went away during it, or no internet), and when the
 * system finds the network working. Pure Kotlin, covered by JVM unit tests.
 */
object NetworkRecheck {

    /** The waits before the retries in a row after checks without a verdict; after the last one the usual reasons only. */
    private val RETRY_DELAYS_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)

    val MAX_RETRIES: Int get() = RETRY_DELAYS_MS.size

    /** The wait before retry number [retry] (1 = the first) in this network, null when no more retries are due. */
    fun retryDelayMs(retry: Int): Long? = RETRY_DELAYS_MS.getOrNull(retry - 1)

    /** What of a network's capabilities matters here: the system's own check (VALIDATED) and a login page (CAPTIVE_PORTAL). */
    data class Capabilities(val validated: Boolean, val captivePortal: Boolean)

    enum class Trigger(val text: String) {
        PORTAL_LEFT("captive portal left"),
        VALIDATED("network validated"),
    }

    /**
     * What changed when the network's capabilities went from [before] to [after], null when nothing that matters: it
     * left a captive portal, or became validated. Null [before] is the first report of the network (its own check
     * runs already). The signals only start a check and never decide its verdict: in a network with whitelists the
     * system's check (Google addresses) usually fails, and a portal can be faked.
     */
    fun trigger(before: Capabilities?, after: Capabilities): Trigger? = when {
        before == null -> null
        before.captivePortal && !after.captivePortal -> Trigger.PORTAL_LEFT
        !before.validated && after.validated -> Trigger.VALIDATED
        else -> null
    }

    /** A check on these signals at most this often in one network: the network decides when they come. */
    const val TRIGGER_MIN_INTERVAL_MS = 60_000L

    /**
     * Whether [trigger] starts a check of the current network now. Leaving a portal does: a result found behind the
     * portal is not the network's. VALIDATED comes a second or two after every ordinary network appears, while its
     * own check runs: it starts one only when no check runs and the last one ended without a verdict ([awaitingVerdict]),
     * so a working network is not checked twice and a running check is never cut short. Either waits
     * [TRIGGER_MIN_INTERVAL_MS] after the last check these signals started in this network ([sinceLastTriggerMs], null
     * when none), so a network that flips them cannot loop checks.
     */
    fun startsCheck(
        trigger: Trigger,
        checkRunning: Boolean,
        awaitingVerdict: Boolean,
        sinceLastTriggerMs: Long?,
    ): Boolean {
        if (sinceLastTriggerMs != null && sinceLastTriggerMs < TRIGGER_MIN_INTERVAL_MS) return false
        return when (trigger) {
            Trigger.PORTAL_LEFT -> true
            Trigger.VALIDATED -> !checkRunning && awaitingVerdict
        }
    }
}
