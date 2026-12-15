package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.AutoSelectorChecks
import io.nekohasekai.sagernet.simple.config.SimpleConfig

/**
 * What the managed «Авто» selectors hold (design.md D5, simple-ui "Быстрое переключение «Авто»"), apart from the
 * database so that JVM tests cover it; TrafficModes stores the result.
 *
 * Since Crown#153 the core runs them on its own `crown-auto-selector`
 * ([io.nekohasekai.sagernet.simple.autoselector.CrownAutoSelector]): its model has its own passive watch, a 5 s watch
 * of the selected server, a 3.5 s check timeout, and the network input from Android
 * ([io.nekohasekai.sagernet.simple.autoselector.CoreNetworkSignal]) instead of a network check, so the settings below
 * reach the config only when such a selector falls back to `auto-selector` (balancing, or behind an upstream). They
 * stay stored: the classic editor shows them.
 *
 * Their check settings set a server that stops answering aside sooner than the [AutoSelector] defaults, which left
 * 40–100 s without traffic:
 * - [PASSIVE]: the core also judges a server by the connections the apps make through it, so one that leaves them
 *   unanswered or refuses them is set aside after a few failures even while its checks still pass; while real traffic
 *   flows it sends fewer checks.
 * - [WATCH_INTERVAL_SEC]: the server that carries the traffic is checked on its own every 5 s (the lowest the selector
 *   takes) instead of every 15 s. Upstream keeps no per-selector watch interval (AutoSelector.watchIntervalSec is
 *   derived), so the config of a managed selector gets it at build time ([watchIntervalSec], touch point 22).
 * - [PROBE_TIMEOUT_MS]: one check of a server (both requests of it) is given up after 3.5 s instead of the core's
 *   5 s, so a server that accepts the connection and stays silent costs less in each failover step. Measured on modelled
 *   links (#124): a working server's whole check took up to 1.44 s on `umts` and 2.84 s on `edge` (p99), so 3.5 s keeps
 *   a margin over `edge`. The selector's direct network check (`connectivity_url`) keeps the core's 5 s
 *   (sing-box patch 0002 of the core): with this limit a slow local network was once taken for down. Also set at build
 *   time ([probeTimeoutMs], touch point 22).
 *
 * Their network check ([connectivityUrl]) is an address that answers in a whitelisted network. Without one the config
 * falls back to the global direct test URL, which the whitelists may close: the core then takes the network for down,
 * freezes the choice and never moves to the servers for whitelists.
 *
 * The other fields keep their defaults: `dial_retries` 2 is how many other servers a connection that cannot connect
 * tries at once, so fewer would only fail more connections; `expected` 3 already keeps standbys confirmed.
 */
object ManagedAuto {

    /** Raised when the check settings below change; an existing selector is moved to them once per version. */
    const val TUNING_VERSION = 1L

    const val PASSIVE = true
    const val WATCH_INTERVAL_SEC = 5
    const val PROBE_TIMEOUT_MS = 3500

    /** The [AutoSelector] default the selectors were made with before [TUNING_VERSION] 1. */
    private const val OLD_PASSIVE = false

    /**
     * Markers of a move to [TUNING_VERSION] 1 that is stored but not yet confirmed. [PENDING_PASSIVE] is the one
     * written now; [PENDING_BOTH] and [PENDING_WATCH] may still be stored from builds that also moved a stored watch
     * interval, which upstream no longer keeps: both mean that passive moved, and [PENDING_WATCH] that only the interval
     * did (nothing left to confirm).
     */
    const val PENDING_BOTH = -1L
    const val PENDING_PASSIVE = -2L
    const val PENDING_WATCH = -3L

    /** The network check when no address of the configuration passes the selector's check (never with the bundled one). */
    const val FALLBACK_CONNECTIVITY_URL = "https://ya.ru/"

    /**
     * The network check of the managed selectors: the first address of [SimpleConfig.probesAllowed] (they answer in a
     * whitelisted network) that the selector takes. Never empty, which would fall back to the global direct test URL.
     */
    fun connectivityUrl(config: SimpleConfig): String =
        config.probesAllowed.firstOrNull { AutoSelectorChecks.autoSelectorUrl(it).isEmpty() } ?: FALLBACK_CONNECTIVITY_URL

    /** A new managed selector over [groups], [firstTier] the name filter of its first tier, [connectivityUrl] its network check. */
    fun create(name: String, groups: List<Long>, firstTier: String, connectivityUrl: String): AutoSelector =
        AutoSelector().apply {
            this.name = name
            gids = ArrayList(groups)
            strategy = AutoSelector.STRATEGY_PRIORITY
            tiers = arrayListOf(AutoSelector.Tier(-1, firstTier))
            connectivityURL = connectivityUrl
            passive = PASSIVE
        }

    /** The watch interval of a selector's config: [WATCH_INTERVAL_SEC] for a [managed] one, never above its interval. */
    fun watchIntervalSec(selector: AutoSelector, managed: Boolean): Int =
        if (managed) minOf(WATCH_INTERVAL_SEC, selector.intervalSec) else selector.watchIntervalSec

    /** The check timeout of a selector's config: [PROBE_TIMEOUT_MS] for a [managed] one, none (the core's) otherwise. */
    fun probeTimeoutMs(managed: Boolean): Int? = if (managed) PROBE_TIMEOUT_MS else null

    /** What [update] did: whether the selector must be saved, and the tuning marker to store with it. */
    data class Update(val save: Boolean, val tuning: Long)

    /**
     * Brings the stored selector [existing] up to date: the groups, tiers, strategy and network check always (an edit
     * in the classic editor is put back), and its check setting by the stored marker [tuning]:
     * - [TUNING_VERSION]: done, nothing is moved again (a value put back by hand stays);
     * - older (0 = never): passive still at its old default moves, one set otherwise (in the classic editor) stays;
     *   when it moved the marker becomes [PENDING_PASSIVE] (moved, but not yet seen stored);
     * - pending: the next ensure confirms it. Only when passive is back at its old default (a stale whole-selector save
     *   of `:bg`, which loaded it before the move, put the old JSON back) it moves again, once: the marker becomes
     *   [TUNING_VERSION] with it. An old value alone cannot tell that stale save from the user putting the setting
     *   back in the classic editor before the confirmation, so such an edit is undone at most this one time and stays
     *   when repeated.
     */
    fun update(existing: AutoSelector, groups: List<Long>, firstTier: String, connectivityUrl: String, tuning: Long): Update {
        var changed = false
        val tiers = listOf(AutoSelector.Tier(-1, firstTier))
        if (existing.gids != groups || existing.tiers != tiers || !existing.prioritized ||
            existing.connectivityURL != connectivityUrl
        ) {
            existing.gids = ArrayList(groups)
            existing.tiers = ArrayList(tiers)
            existing.strategy = AutoSelector.STRATEGY_PRIORITY
            existing.connectivityURL = connectivityUrl
            changed = true
        }
        if (tuning == TUNING_VERSION || tuning == PENDING_WATCH) return Update(changed, TUNING_VERSION)
        val movePassive = existing.passive == OLD_PASSIVE
        if (movePassive) existing.passive = PASSIVE
        val marker = when {
            tuning == PENDING_BOTH || tuning == PENDING_PASSIVE -> TUNING_VERSION
            movePassive -> PENDING_PASSIVE
            else -> TUNING_VERSION
        }
        return Update(changed || movePassive, marker)
    }
}
