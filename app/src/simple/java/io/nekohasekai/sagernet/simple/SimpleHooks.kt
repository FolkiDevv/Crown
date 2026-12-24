package io.nekohasekai.sagernet.simple

import android.os.SystemClock
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.simple.autoselector.AutoMemory
import io.nekohasekai.sagernet.simple.autoselector.ExhaustedPool
import io.nekohasekai.sagernet.simple.autoselector.WarmCutoff
import io.nekohasekai.sagernet.simple.modes.AutoRegime
import io.nekohasekai.sagernet.simple.modes.ManagedAuto
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.simple.repair.ServiceConnects
import io.nekohasekai.sagernet.simple.regime.NetworkRegimeWatcher
import io.nekohasekai.sagernet.simple.regime.RegimeStore
import io.nekohasekai.sagernet.simple.regime.WhitelistZoneState
import io.nekohasekai.sagernet.simple.subs.FetchMark
import io.nekohasekai.sagernet.simple.subs.SubscriptionAlerts
import io.nekohasekai.sagernet.simple.subs.SubscriptionState
import io.nekohasekai.sagernet.simple.telemetry.ConnectionTelemetry
import io.nekohasekai.sagernet.simple.telemetry.ProcessSummary
import io.nekohasekai.sagernet.simple.telemetry.TelemetryStability
import io.throneproj.mobile.Instance

/**
 * Calls from the service in `:bg` (design.md D2, touch point 6 in `bg/BaseService.kt`). Batch 2 keeps the start of
 * the connection for the home screen's timer; batch 6 starts and stops the network watcher (NetworkRegimeWatcher) here.
 *
 * State the UI process reads lives in DataStore keys with the `simple_` prefix (design.md D3), never in AIDL.
 */
object SimpleHooks {

    /** `SystemClock.elapsedRealtime()` of the first Connected of this connection, 0 = not connected. */
    const val KEY_CONNECTED_SINCE = "simple_connected_since"

    /** Counts the starts of a core (also restarts in place), so the simple UI can tell one happened meanwhile. */
    const val KEY_SERVICE_STARTS = "simple_service_starts"

    /** A restart in place is in flight: the connection goes on and keeps its start. Lives only in `:bg`. */
    @Volatile
    private var restarting = false

    /**
     * Called right after the service reports Connecting (also a restart in place): the network check of «Авто» starts
     * with the connect, not after it. A start that fails ends it in [onServiceStopped].
     */
    @JvmStatic
    fun onServiceConnecting() = guarded { NetworkRegimeWatcher.serviceConnecting() }

    /** Called just before the service reports Connected, so the UI finds the time when it gets the state. */
    @JvmStatic
    fun onServiceStarted() = guarded {
        // First: pure and in memory, so nothing below that throws can leave the remote «Починка» without the connect.
        ServiceConnects.started()
        val since = ConnectionClock.startedAt(
            stored = DataStore.configurationStore.getLong(KEY_CONNECTED_SINCE) ?: 0L,
            restarting = restarting,
            now = SystemClock.elapsedRealtime(),
        )
        restarting = false
        DataStore.configurationStore.putLong(KEY_CONNECTED_SINCE, since)
        countStart()
        ServiceRestore.onConnected(app)
        TelemetryStability.onVpnState(ProcessSummary.VPN_CONNECTED)
        NetworkRegimeWatcher.serviceStarted()
        ConnectionTelemetry.onConnected()
        ConnectionTelemetry.closeDueLater()
    }

    /**
     * Called just before the service reports Stopped. [restart]: a new core starts in place right after (a switch or
     * a reload), which the home screen shows as reconnecting and which keeps the start time.
     */
    @JvmStatic
    fun onServiceStopped(restart: Boolean) = guarded {
        ServiceConnects.stopped()
        // Before the start of the connection is forgotten below: a refused restore ends the session it left.
        ConnectionTelemetry.onStopped(restart)
        if (!restart) ConnectionTelemetry.closeDueLater()
        restarting = restart
        TelemetryStability.onVpnState(if (restart) ProcessSummary.VPN_RESTARTING else ProcessSummary.VPN_STOPPED)
        if (!restart) DataStore.configurationStore.remove(KEY_CONNECTED_SINCE)
        // The new core of a restart reads its settings after this, before it reports Connected: counting it here
        // already lets an app list edit see that the core may have taken the edit's staged per-app keys.
        if (restart) countStart()
        if (!restart) NetworkRegimeWatcher.serviceStopped()
    }

    /**
     * An in-place restart is about to build its next core while the old one still runs: the build reads the per-app
     * keys before [onServiceStopped], so the start counts here already (counted again there; only a change matters).
     */
    @JvmStatic
    fun onRestartBuilding() = guarded { countStart() }

    /**
     * Touch point 32 (BoxInstance.launch): a core just started, before the service reports Connected. «Авто» puts the
     * stored network check's result into effect by clash mode (AutoRegime), since the core itself starts with the mode
     * its cache file kept from the last run.
     */
    @JvmStatic
    fun onCoreStarted(box: Instance) = guarded { AutoRegime.applyTo(box, "core started") }

    /**
     * A subscription fetch ended (touch point 9 in `group/SubscriptionRefresh.kt`): [deviceLimit] the panel's device
     * limit headers, [servers] the answer had servers, [announce] it had an announcement. Keeps the mark of
     * simple-ui "Сообщения подписки" until a fetch brings servers again; a failed fetch changes nothing else.
     */
    @JvmStatic
    fun onSubscriptionFetched(gid: Long, deviceLimit: Boolean, servers: Boolean, announce: Boolean) = guarded {
        val mark = when {
            deviceLimit -> FetchMark.LIMIT
            servers -> FetchMark.NONE
            announce -> FetchMark.EMPTY
            else -> return@guarded
        }
        SubscriptionState.setMark(gid, mark)
    }

    /** What a refresh refused for the device limit reports (the classic diff or error, the simple snackbar). */
    @JvmStatic
    fun deviceLimitMessage(announce: String): String {
        val text = app.getString(R.string.simple_notice_limit_text)
        return if (announce.isBlank()) text else text + "\n\n" + announce.trim()
    }

    /** A subscription update is through, whatever its outcome: the notifications of its state (in `:bg`). */
    @JvmStatic
    fun onSubscriptionRefreshed(gid: Long) = guarded {
        SubscriptionAlerts.check(app, gid)
    }

    private fun countStart() {
        val store = DataStore.configurationStore
        store.putLong(KEY_SERVICE_STARTS, (store.getLong(KEY_SERVICE_STARTS) ?: 0L) + 1)
    }

    /**
     * Touch point 22 (ConfigGenerator.buildAutoSelectorGroup): the watch interval of auto-selector [selectorId]'s
     * config, the short one of a managed «Авто» ([io.nekohasekai.sagernet.simple.modes.ManagedAuto.watchIntervalSec]).
     * Upstream's value when the settings cannot be read.
     */
    @JvmStatic
    fun watchIntervalSec(selectorId: Long, selector: AutoSelector): Int = try {
        ManagedAuto.watchIntervalSec(selector, isManagedAuto(selectorId))
    } catch (e: Exception) {
        Logs.w(e)
        selector.watchIntervalSec
    } catch (e: LinkageError) {
        // No app context (the generator in JVM unit tests): DataStore fails to initialize.
        Logs.w(e)
        selector.watchIntervalSec
    }

    /**
     * Touch point 22 (ConfigGenerator.buildAutoSelectorGroup): the check timeout of auto-selector [selectorId]'s config,
     * the short one of a managed «Авто» ([io.nekohasekai.sagernet.simple.modes.ManagedAuto.probeTimeoutMs]); null
     * (the core's default) for the others and when the settings cannot be read.
     */
    @JvmStatic
    fun probeTimeoutMs(selectorId: Long): Int? = try {
        ManagedAuto.probeTimeoutMs(isManagedAuto(selectorId))
    } catch (e: Exception) {
        Logs.w(e)
        null
    } catch (e: LinkageError) {
        // No app context (the generator in JVM unit tests): DataStore fails to initialize.
        Logs.w(e)
        null
    }

    /**
     * Touch point 37 (SettingsMapper's selector store, read by AutoSelectorPlanner and ConfigGenerator's warm health):
     * unix seconds before which a stored result of auto-selector [selectorId]'s members was taken in another network
     * ([WarmCutoff]) for a managed «Авто»; 0 (every result counts, upstream's) for the others and when the settings
     * cannot be read.
     */
    @JvmStatic
    fun warmCutoff(selectorId: Long, now: Long): Long = try {
        if (!isManagedAuto(selectorId)) {
            0L
        } else {
            val since = RegimeStore.networkSince()
            val network = RegimeStore.currentNetwork()
            val bootMs = System.currentTimeMillis() - SystemClock.elapsedRealtime()
            WarmCutoff.of(since, network, now, bootMs).also {
                val seen = since?.let { (handle, atMs) -> "network $handle seen at ${atMs / 1000}" } ?: "no network seen"
                Logs.i("[Auto selector] results count from ${now - it} s ago (network now $network, $seen)")
            }
        }
    } catch (e: Exception) {
        Logs.w(e)
        0L
    } catch (e: LinkageError) {
        // No app context (the generator in JVM unit tests): DataStore fails to initialize.
        Logs.w(e)
        0L
    }

    /**
     * Touch point 39 (SettingsMapper's selector store, read by ConfigGenerator.buildAutoSelectorGroup): whether
     * auto-selector [selectorId] is one Crown builds («Авто», «Авто · белые списки», the country), which runs on the
     * core's own `crown-auto-selector` ([io.nekohasekai.sagernet.simple.autoselector.CrownAutoSelector]). False (upstream's
     * `auto-selector`) when the settings cannot be read.
     */
    @JvmStatic
    fun crownAutoSelector(selectorId: Long): Boolean = try {
        TrafficModes.isManagedSelector(selectorId)
    } catch (e: Exception) {
        Logs.w(e)
        false
    } catch (e: LinkageError) {
        // No app context (the generator in JVM unit tests): DataStore fails to initialize.
        Logs.w(e)
        false
    }

    /**
     * Touch point 40 (BoxInstance.loadConfig): the core about to be made for [build] learns from its servers when the
     * switch is on ([io.nekohasekai.sagernet.simple.autoselector.AutoMemory]). A failure never stops the start: «Авто»
     * then runs without its memory. The core remembers by network, so it hears of the network first.
     */
    @JvmStatic
    suspend fun prepareLearning(options: io.throneproj.mobile.StartOptions, build: io.nekohasekai.sagernet.outbound.config.AutoSelectorBuild?) {
        if (build?.crown == true) io.nekohasekai.sagernet.simple.autoselector.CoreNetworkSignal.awaitFirstWord()
        runCatching { AutoMemory.prepare(options, build) }.onFailure { Logs.w(it) }
    }

    /** Whether [selectorId] is one of the managed «Авто» selectors. Reads the settings, so it may throw. */
    private fun isManagedAuto(selectorId: Long): Boolean {
        if (selectorId <= 0L) return false
        val store = DataStore.configurationStore
        return store.getLong(TrafficModes.KEY_MANAGED_AUTO) == selectorId ||
            store.getLong(TrafficModes.KEY_MANAGED_AUTO_WHITELIST) == selectorId
    }

    /**
     * Touch point 33 (AutoSelectorRuntime.onExhausted): the network watcher's last check of the physical network now
     * found no internet, so no server can answer and a rebuild would only restart the core for nothing. False when no
     * such check ran in this run, when it is old ([ExhaustedPool.NO_INTERNET_TRUST_MS]), and once the watcher no longer
     * checks (it does only for the simple UI's «Авто» or a configuration for whitelists): a finding left from before a
     * mode change is never checked again.
     */
    @JvmStatic
    fun networkUnusable(): Boolean {
        return try {
            val (finding, atMs) = NetworkRegimeWatcher.currentNetworkFinding() ?: return false
            ExhaustedPool.networkUnusable(finding, SystemClock.elapsedRealtime() - atMs) &&
                ((TrafficModes.isModeStored() && TrafficModes.mode() == TrafficMode.AUTO) || WhitelistZoneState.use() != null)
        } catch (e: Exception) {
            Logs.w(e)
            false
        }
    }

    /** The service must never fail because of the simple UI. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Logs.w(e)
        }
    }
}

/** The pure rules of [SimpleHooks.KEY_CONNECTED_SINCE], covered by JVM unit tests. */
object ConnectionClock {

    /** A restart keeps a plausible stored start; anything else starts the clock now. */
    fun startedAt(stored: Long, restarting: Boolean, now: Long): Long =
        if (restarting && isValid(stored, now)) stored else now

    /** A start from this boot (elapsedRealtime restarts at boot, so a later value is left from an earlier one). */
    fun isValid(since: Long, now: Long): Boolean = since in 1..now
}
