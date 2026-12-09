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

    /**
     * The reason to check the same network when its capabilities change from [before] to [after], null when none: it
     * became validated, or left a captive portal. Null [before] is the first report of the network (its own check
     * runs already). The signals only start a check and never decide its verdict: in a network with whitelists the
     * system's check (Google addresses) usually fails, and a portal can be faked.
     */
    fun capabilityReason(before: Capabilities?, after: Capabilities): String? = when {
        before == null -> null
        !before.validated && after.validated -> "network validated"
        before.captivePortal && !after.captivePortal -> "captive portal left"
        else -> null
    }
}
