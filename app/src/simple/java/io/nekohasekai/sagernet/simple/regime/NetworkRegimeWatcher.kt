package io.nekohasekai.sagernet.simple.regime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorRuntime
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.simple.config.SimpleConfigRepo
import io.nekohasekai.sagernet.simple.modes.AutoRegime
import io.nekohasekai.sagernet.simple.modes.Managed
import io.nekohasekai.sagernet.simple.modes.RunningCore
import io.nekohasekai.sagernet.simple.modes.ServiceChange
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import io.nekohasekai.sagernet.simple.modes.TrafficModeApplier
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.simple.telemetry.ConnectionTelemetry
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Finds out whether the physical network has whitelists while the VPN is on (design.md D6, traffic-modes "Моменты
 * проверки белых списков"). Lives in `:bg`: SimpleHooks starts it when the service starts to connect and stops it
 * with the service, so with the VPN off nothing is checked. A check runs as soon as the VPN starts to connect,
 * when the physical network changes, when the user chooses «Авто» ([requestCheck]), every 15 minutes in a mobile
 * network, and in a mobile network with the screen on
 * as soon as the running «Авто» hints at whitelists, and with the screen on in any network as soon as it hints that
 * whitelists found there ended ([SelectorHint], [onSelectorPoll]). Checks run in «Авто», and in any mode
 * while a configuration for whitelists is in effect (the mode «Белые списки», a server for whitelists chosen by hand:
 * traffic-modes «Подсказка вне зоны белых списков»); a choice of one asks for a check too.
 *
 * The physical network comes from a ConnectivityManager callback of its own on its own thread (PhysicalNetworkMonitor,
 * the request DefaultNetworkListener makes; DefaultNetworkListener itself only if the system refuses it), so the
 * upstream listeners queued on DefaultNetworkListener's thread never delay it. Checks run one at a time through
 * [ProbeGate]: a new one cancels the one in flight, and a result is stored (`simple_regime`) and applied only when it is the latest check, its network is still
 * the physical network and the user did not change the mode meanwhile (TrafficModeApplier.applyRegime decides that in
 * one database transaction with the mode's own writes). After a network change the result in force stays for a short
 * hold ([RegimeHold]): the new network's result, checked or remembered ([RecentRegimes]), changes the rules only once
 * it has held a moment, and a network that comes back meanwhile changes nothing. «Авто» shows no notification; the home screen's mode card
 * tells. A configuration for whitelists in a network found without them gets a notification with sound, repeated every
 * 15 minutes while it stays so ([updateWarning]), next to the home screen's card.
 */
object NetworkRegimeWatcher {

    /** The simple UI asks for a check (the user chose «Авто»); only a running watcher hears it. */
    private const val ACTION_CHECK = "io.nekohasekai.sagernet.simple.CHECK_REGIME"

    /** The UI process applied a choice it could not see the service take: the connected core is compared with it. */
    private const val ACTION_VERIFY = "io.nekohasekai.sagernet.simple.VERIFY_RUNNING"

    /** How long a connected core runs without a restart before [verifyLater] compares it (the UI's own reload first). */
    private const val VERIFY_STEADY_MS = 10_000L

    /** The user left the configuration for whitelists (UI process): the repeating notification ends now. */
    private const val ACTION_WARNING_OFF = "io.nekohasekai.sagernet.simple.WHITELIST_ZONE_OFF"

    /** The check in a mobile network repeats this often. */
    private const val MOBILE_INTERVAL_MS = 15 * 60_000L

    /** How often the running auto-selector's state is read for a [SelectorHint]. */
    private const val HINT_POLL_MS = 5_000L

    /** The wait before the second look at an inconclusive or partial result. */
    private const val RECHECK_DELAY_MS = 3_000L

    /** How long a routing changed while the service connects waits for it to be connected. */
    private const val CONNECT_WAIT_MS = 60_000L
    private const val POLL_MS = 500L

    /** A mode was applied (UI process): the running core takes the clash mode it asks for (AutoRegime). */
    private const val ACTION_SYNC_RULES = "io.nekohasekai.sagernet.simple.SYNC_AUTO_RULES"

    /** How often the notification about a configuration for whitelists outside the whitelists comes again. */
    private const val REMIND_INTERVAL_MS = 15 * 60_000L


    private val gate = ProbeGate<Long>()
    private val lock = Any()

    /** One per run of the service; null while the VPN is off. */
    @Volatile
    private var session: Session? = null

    private class Session(val scope: CoroutineScope) {
        /** The listener's key: a stop of an earlier run never removes the listener of this one. */
        val key = Any()

        /** The physical network's own callback; null when the system refused it and DefaultNetworkListener is used. */
        var monitor: PhysicalNetworkMonitor? = null
        var listener: Job? = null
        var receiver: BroadcastReceiver? = null

        /** The physical network as last reported, null while there is none. */
        @Volatile
        var network: Network? = null
        var check: Job? = null

        /** The network [check] runs on (under [lock]). */
        var checkNetwork: Long? = null

        /** A retry of a check without a verdict ([retryLater]); null while none waits. Any new check cancels it. */
        var retry: Job? = null

        /**
         * Retries in a row in this network: a new network, or a check with a verdict, starts the count again, so above
         * zero the last check of this network ended without a verdict.
         */
        var retries = 0

        /** SystemClock.elapsedRealtime of the last check [onRecheck] started in this network, null before one. */
        var lastTriggerMs: Long? = null

        /**
         * SystemClock.elapsedRealtime at the start of the last check, null before the first one. A retry does not move
         * it: retries must not hold back a [SelectorHint] check.
         */
        var lastCheckMs: Long? = null

        /**
         * Hint checks in a row ([SelectorHint.MAX_IN_ROW]): a new network, or a check of any reason that changes the
         * result, starts the count again, so only repeats of the same result are capped.
         */
        var hintsInRow = 0

        /** Only [onSelectorPoll]: the last tier signal it saw, and when «Авто» last came back to an ordinary server (network, ms). */
        var lastTier: SelectorHint.TierSeen? = null
        var returned: Pair<Long, Long>? = null

        /** Whether a physical network was reported in this run yet: the first one is the check of the connection. */
        var sawNetwork = false

        /** The service reported Connected in this run ([serviceStarted]); before it no warning is shown ([updateWarning]). */
        @Volatile
        var connected = false

        /** A result changed the routing while the service was not connected: waits for Connected, then reloads. */
        var pendingReload: Job? = null

        /** Compares the connected core with the stored choice ([verifyLater]); null while no comparison waits. */
        var verify: Job? = null

        /** A reload [verifyLater] sent is sent once per choice: one that did not bring it would only loop. */
        val verifyGuard = RunningCore.ReloadGuard()

        /** Posts the notification about a configuration for whitelists and repeats it; null while there is none. */
        var warning: Job? = null

        /**
         * The regime last applied in this run, for the telemetry's regime_change: a check on a new network forgets the
         * stored one before it has a result of its own, and the next check must still see what was in force.
         */
        @Volatile
        var applied: String? = null

        /**
         * The last finding of this run's checks with its network: a result accepted (stored and in force) or
         * [Regime.NO_INTERNET], which is never stored. Read through [currentNetworkResult]; set by [remember].
         */
        @Volatile
        var lastResult: RegimeRecord? = null

        /** `SystemClock.elapsedRealtime()` of the check that set [lastResult]; read through [currentNetworkFinding]. */
        var lastResultAtMs = 0L

        /** What [onSelectorPoll] last read from the database, until an event that may change it ([remember], [forgetPollFacts]). */
        @Volatile
        var pollFacts: PollFacts? = null

        /** Under [lock]: grows with each [forgetPollFacts], so a read that raced one is not kept. */
        var pollFactsEpoch = 0

        /**
         * During a hold ([hold]): the network whose stored result stays in force after a network change; null while no
         * hold runs. Read without [lock] by [rulesHeld].
         */
        @Volatile
        var held: Long? = null

        /** `SystemClock.elapsedRealtime()` the current network arrived during the hold: a verdict waits [RegimeHold.SETTLE_MS] from it. */
        @Volatile
        var heldArrivedMs = 0L

        /** The hold's timers: the new network settled ([onSettled]) and the hold ran out ([onHoldOver]). */
        var settle: Job? = null
        var holdOver: Job? = null
    }

    /** What a network change does to the result in force ([hold]). */
    private enum class Hold {
        /** No hold: the change forgets the result of the network before, as without one. */
        NONE,

        /** The result in force stays for now; the new network is checked. */
        HOLDING,

        /** Back in the network whose result is in force, and it is known in this run: nothing changes, no check. */
        BACK,
    }

    /** The database's answer for [SelectorHint.decide] in [network] while [selectorId] runs. */
    private class PollFacts(
        val network: Long,
        val selectorId: Long,
        val managed: Managed,
        val mode: TrafficMode?,
        /** The stored result if it is of [network]. */
        val stored: RegimeRecord?,
    )

    /**
     * SimpleHooks: the service reports Connecting. The first start of a connection starts the watcher, so the network is
     * checked while the core is built: a verdict stored before the core starts is the clash mode it starts with
     * (AutoRegime). A restart in place finds it running.
     */
    fun serviceConnecting() = synchronized(lock) {
        if (session != null) return@synchronized
        val started = Session(CoroutineScope(SupervisorJob() + Dispatchers.Default))
        session = started
        Logs.i("simple regime: watcher started with the VPN connecting")
        started.receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = when (intent.action) {
                ACTION_WARNING_OFF -> onWarningOff(started)
                ACTION_VERIFY -> verifyLater(started, "asked by the UI process")
                ACTION_SYNC_RULES -> onRulesSyncRequested(started)
                else -> onCheckRequested(started)
            }
        }.also { register(it) }
        val monitor = PhysicalNetworkMonitor(
            onChange = { onNetwork(started, it) },
            onRecheck = { network, why -> onRecheck(started, network, why) },
        )
        if (monitor.start()) {
            started.monitor = monitor
        } else {
            // Not in the session's scope: a stop must still find out whether the start reached the listener.
            started.listener = GlobalScope.launch(Dispatchers.Default) {
                DefaultNetworkListener.start(started.key) { onNetwork(started, it) }
            }
        }
        started.scope.launch {
            while (isActive) {
                delay(MOBILE_INTERVAL_MS)
                onTimer(started)
            }
        }
        started.scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HINT_POLL_MS)
                try {
                    onSelectorPoll(started)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
        }
    }

    /**
     * SimpleHooks: a core is about to report Connected; the first one of a connection does what needs it connected.
     * A watcher that did not start with the connect ([serviceConnecting] failed) starts now.
     */
    fun serviceStarted() {
        val owner = synchronized(lock) {
            if (session == null) serviceConnecting()
            val owner = session ?: return
            if (owner.connected) return
            owner.connected = true
            owner
        }
        Logs.i("simple regime: the VPN connected")
        // A choice the UI process applied while this first core connected was asked for before anyone listened.
        verifyLater(owner, "VPN connected")
        owner.scope.launch(Dispatchers.IO) {
            AutoRegime.sync("VPN connected")
            // A check that ended before Connected kept its warning back ([updateWarning]).
            currentNetwork(owner)?.let { updateWarning(owner, it) }
        }
    }

    /** The physical network the running watcher sees (its results are accepted for it), null while the VPN is off or none. */
    fun physicalNetwork(): Long? = session?.network?.networkHandle

    /**
     * Whether the stored result stays in force whatever network it is of: right after a network change, until the new
     * network has a result or the hold runs out ([hold]). AutoRegime.wanted reads it.
     */
    fun rulesHeld(): Boolean = session?.held != null

    /**
     * What the last check of this run of the service that found anything found in the physical network now:
     * [Regime.NORMAL] or [Regime.WHITELIST] (accepted and stored), or [Regime.NO_INTERNET] (never stored). null while
     * the VPN is off, there is no physical network, or no check of this one ended with a finding in this run. `:bg` only.
     */
    fun currentNetworkResult(): Regime? {
        val owner = session ?: return null
        val handle = owner.network?.networkHandle ?: return null
        return owner.lastResult?.takeIf { it.network == handle }?.regime
    }

    /**
     * [currentNetworkResult] with the `SystemClock.elapsedRealtime()` of the check that found it, both of the same
     * check; null when there is none.
     */
    fun currentNetworkFinding(): Pair<Regime, Long>? = synchronized(lock) {
        val owner = session ?: return null
        val handle = owner.network?.networkHandle ?: return null
        val regime = owner.lastResult?.takeIf { it.network == handle }?.regime ?: return null
        regime to owner.lastResultAtMs
    }

    /**
     * SimpleHooks: the service stopped for good (not a restart in place); no more checks until the next start. With
     * the VPN off the device may change networks unnoticed: the next connection holds the stored result only until its
     * network has a result, at most [RegimeHold.MAX_MS] ([hold]), so «Авто» needs nothing put back here.
     */
    fun serviceStopped() {
        stopWatching()
        runCatching { RegimeStore.setWhitelistRulesRunning(false) }.onFailure { Logs.w(it) }
    }

    /** Ends the running session; false when none ran. */
    private fun stopWatching(): Boolean = synchronized(lock) {
        val stopped = session ?: return@synchronized false
        session = null
        gate.invalidate()
        if (stopped.check?.isActive == true) Logs.i("simple regime: the VPN stopped, the check in flight is cancelled")
        stopped.scope.cancel()
        // With the VPN off no configuration runs, and nothing would take the notification away later.
        WhitelistZoneNotifications.cancel(app)
        stopped.receiver?.let { runCatching { app.unregisterReceiver(it) }.onFailure { Logs.w(it) } }
        stopped.monitor?.stop()
        val listener = stopped.listener
        if (listener != null) {
            GlobalScope.launch(Dispatchers.Default) {
                listener.join()
                DefaultNetworkListener.stop(stopped.key)
            }
        }
        Logs.i("simple regime: watcher stopped with the VPN, no checks until it connects again")
        true
    }

    /**
     * The user chose «Авто», or a configuration for whitelists, in the simple UI (UI process): a running watcher checks
     * the current network. With the VPN off nobody receives it, and the check runs when the VPN connects.
     */
    fun requestCheck(context: Context) {
        context.sendBroadcast(Intent(ACTION_CHECK).setPackage(context.packageName))
    }

    /**
     * The user left the configuration for whitelists (UI process): a running watcher stops repeating the notification,
     * so a configuration for whitelists chosen again soon after warns at once.
     */
    fun warningOff(context: Context) {
        context.sendBroadcast(Intent(ACTION_WARNING_OFF).setPackage(context.packageName))
    }

    /**
     * TrafficModeApplier (UI process) applied a server or mode while the service could not reload at once, and this
     * process may be gone before it can: a running watcher compares the core with the stored choice once it is
     * connected ([verifyLater]). With the VPN off nobody receives it, and the next start reads the stored choice.
     */
    fun requestVerify(context: Context) {
        context.sendBroadcast(Intent(ACTION_VERIFY).setPackage(context.packageName))
    }

    /**
     * TrafficModeApplier applied a mode: a running watcher sets the clash mode the stored state asks for now
     * (AutoRegime), since «Авто» and the other modes on the smart profile run the same config. With the VPN off nobody
     * receives it, and the next core sets it when it starts.
     */
    fun requestRulesSync(context: Context) {
        context.sendBroadcast(Intent(ACTION_SYNC_RULES).setPackage(context.packageName))
    }

    // ------------------------------------------------------------------------------------------------ events

    /** The monitor's (or DefaultNetworkListener's) thread: a new physical network, the same one again, or none. */
    private fun onNetwork(owner: Session, network: Network?) = synchronized(lock) {
        if (session !== owner) return@synchronized
        val previous = owner.network
        if (network == previous) return@synchronized
        owner.network = network
        owner.hintsInRow = 0
        owner.retries = 0
        owner.lastTriggerMs = null
        cancelRetry(owner)
        forgetPollFacts(owner)
        // The warning was about the network before; the new one's check brings it back if it is found without whitelists.
        stopWarning(owner)
        WhitelistZoneState.changed(app, network?.networkHandle, fromWatcher = true)
        if (network == null) {
            gate.invalidate()
            owner.check?.cancel()
            owner.check = null
            // A hold runs on: the result in force stays until a network has held long enough or the hold runs out.
            Logs.i("simple regime: no physical network, checks wait for one")
            return@synchronized
        }
        val first = !owner.sawNetwork
        val reason = if (!first) "network changed" else if (owner.connected) "VPN connected" else "VPN connecting"
        owner.sawNetwork = true
        // For the home screen's count of working servers: only health from after this moment is about this network.
        val handle = network.networkHandle
        val seenAt = System.currentTimeMillis()
        owner.scope.launch(Dispatchers.IO) {
            runCatching { RegimeStore.writeNetworkSince(handle, seenAt) }.onFailure { Logs.w(it) }
        }
        // The first network of a connection holds too: the result stored before it (usually the clash mode the core's
        // cache starts with) stays while the core is built, so a check that ends after the core started does not
        // switch it to the smart rules and back. No change came before it that could flap back: its verdict, checked or
        // remembered, applies at once, without the settle time.
        when (hold(owner, handle, settleMs = if (first) 0L else RegimeHold.SETTLE_MS)) {
            // A network that comes back keeps its handle, but its check starts over: what was found in it before is gone.
            Hold.NONE -> owner.lastResult = null
            // Kept: it is of the network whose result is in force, and counts again if that one comes back.
            Hold.HOLDING -> Unit
            Hold.BACK -> return@synchronized
        }
        start(owner, network, reason)
    }

    /**
     * Under [lock], a network change to [handle] (also the first network of the run): the stored result stays in force
     * until [handle] has held [settleMs] ([RegimeHold.SETTLE_MS], 0 for the first network of a connection) and has a
     * result of its own, at most [RegimeHold.MAX_MS] ([RegimeHold]). A network that comes back while its result is still
     * in force changes nothing.
     */
    private fun hold(owner: Session, handle: Long, settleMs: Long): Hold {
        val stored = try {
            RegimeStore.read()?.network
        } catch (e: Exception) {
            Logs.w(e)
            return Hold.NONE
        }
        val held = owner.held
        // A result of the network before was stored meanwhile (it raced this change): that one is in force now, and a
        // finding of any other network is not in force any more.
        if (held != null && stored != held) {
            endHold(owner)
            if (owner.lastResult?.network != stored) owner.lastResult = null
        }
        val known = owner.lastResult?.takeIf { it.network == handle }?.regime
        when (RegimeHold.arrival(handle, held, stored, known)) {
            RegimeHold.Arrival.NONE -> return Hold.NONE
            RegimeHold.Arrival.BACK -> {
                endHold(owner)
                // The check of the network before is not cancelled: its result is discarded (not the latest any more),
                // or, if it is being stored right now, [afterStored] checks this network.
                gate.invalidate()
                Logs.i("simple regime: network $handle came back while its result ${known?.key} was in force: nothing changes, no new check")
                // [onNetwork] stopped the warning of the network before; this one's comes back if it holds.
                owner.scope.launch(Dispatchers.IO) { updateWarning(owner, handle) }
                return Hold.BACK
            }

            RegimeHold.Arrival.BACK_CHECK -> {
                endHold(owner)
                Logs.i("simple regime: network $handle came back while its result was in force: it stays, the network is checked")
                return Hold.HOLDING
            }

            RegimeHold.Arrival.START -> {
                owner.held = stored
                owner.holdOver = owner.scope.launch {
                    delay(RegimeHold.MAX_MS)
                    onHoldOver(owner)
                }
                Logs.i(
                    "simple regime: physical network $handle, the result of network $stored stays in force until " +
                        "$handle holds $settleMs ms and has its own result, at most ${RegimeHold.MAX_MS} ms"
                )
            }

            RegimeHold.Arrival.CONTINUE ->
                Logs.i("simple regime: physical network $handle, the result of network $held still in force")
        }
        // [awaitSettled] counts [RegimeHold.SETTLE_MS] from it: a shorter [settleMs] moves it back.
        owner.heldArrivedMs = SystemClock.elapsedRealtime() - (RegimeHold.SETTLE_MS - settleMs)
        owner.settle?.cancel()
        owner.settle = owner.scope.launch {
            delay(settleMs)
            onSettled(owner, handle)
        }
        return Hold.HOLDING
    }

    /** Under [lock]: the hold ends, the stored result counts only for its own network again. */
    private fun endHold(owner: Session) {
        owner.held = null
        owner.settle?.cancel()
        owner.settle = null
        owner.holdOver?.cancel()
        owner.holdOver = null
    }

    /** Under [lock]: the hold ends in favour of the current network [handle]; a finding of another network goes. */
    private fun commitHold(owner: Session, handle: Long) {
        if (owner.held == null) return
        endHold(owner)
        if (owner.lastResult?.network != handle) owner.lastResult = null
    }

    /**
     * Under [lock], right after a result of [handle] was stored: the hold ends in its favour. If the physical network
     * changed while it was being stored, that change may have read the result before as in force: the current network
     * is checked, unless a check of it runs. False then.
     */
    private fun afterStored(owner: Session, handle: Long): Boolean {
        if (session !== owner) return false
        // The result in force is [handle]'s now: a finding of another network does not count any more.
        if (owner.lastResult?.network != handle) owner.lastResult = null
        val now = owner.network ?: return false
        if (now.networkHandle == handle) {
            commitHold(owner, handle)
            return true
        }
        if (owner.check?.isActive != true || owner.checkNetwork != now.networkHandle) {
            start(owner, now, "the network changed while the result of network $handle was stored")
        }
        return false
    }

    /**
     * [handle] held [RegimeHold.SETTLE_MS] during the hold: a verdict remembered for it ([RegimeStore.recent]) applies now, and
     * the check in flight confirms or corrects it. Without one the result in force stays until the check or
     * [onHoldOver].
     */
    private suspend fun onSettled(owner: Session, handle: Long) = guarded("settle of network $handle") {
        if (synchronized(lock) { session !== owner || owner.held == null || currentNetwork(owner) != handle }) return@guarded
        val recent = withContext(Dispatchers.IO) { RegimeStore.recent(handle) }
        if (recent == null) {
            return@guarded Logs.i("simple regime: network $handle held ${RegimeHold.SETTLE_MS} ms, no recent result of it: the result in force stays until its check")
        }
        // Once stored, what follows must run: a network change now (or ending the hold, which cancels this very job)
        // would otherwise leave the stored result unapplied and unchecked.
        withContext(NonCancellable) {
            val (verdict, change) = TrafficModeApplier.applyRegime(app, RegimeRecord(recent.regime, handle), remember = false) { _, _ ->
                // Without [lock] (inside the transaction): the check's own result, stored meanwhile, is newer.
                val still = session === owner && owner.held != null && currentNetwork(owner) == handle
                if (still && RegimeStore.read()?.network != handle) ProbeGate.Verdict.ACCEPTED else ProbeGate.Verdict.SUPERSEDED
            }
            if (verdict != ProbeGate.Verdict.ACCEPTED) return@withContext
            val current = synchronized(lock) {
                forgetPollFacts(owner)
                afterStored(owner, handle)
            }
            val age = (System.currentTimeMillis() - recent.atMs) / 1000
            AutoRegime.sync("network $handle: its result ${recent.regime.key} from $age s ago")
            Logs.i(
                "simple regime: network $handle held ${RegimeHold.SETTLE_MS} ms: its result ${recent.regime.key} from $age s ago applied, " +
                    "its check confirms it (service change: ${change.name.lowercase()})"
            )
            owner.applied = recent.regime.key
            // A network change meanwhile told the home screen about the network now; this must not come after it.
            if (current) {
                WhitelistZoneState.changed(app, handle, fromWatcher = true)
                updateWarning(owner, handle)
            }
            oweReload(owner, change)
        }
    }

    /** [RegimeHold.MAX_MS] after the hold began and the current network has no result yet: the smart rules until it has. */
    private suspend fun onHoldOver(owner: Session) = guarded("end of the hold") {
        val handle = synchronized(lock) {
            if (session !== owner || owner.held == null) return@guarded
            // This job is the hold's own timer: ending the hold must not cancel it before it forgets the network before.
            owner.holdOver = null
            val now = owner.network?.networkHandle
            if (now == null) endHold(owner) else commitHold(owner, now)
            now
        } ?: return@guarded Logs.i("simple regime: the hold ran out without a physical network")
        Logs.i("simple regime: network $handle has no result after ${RegimeHold.MAX_MS} ms")
        forgetOtherNetwork(owner, handle) { session === owner && currentNetwork(owner) == handle }
    }

    /** Runs [block] of a timer of the hold; an unexpected failure is logged, never thrown into the service. */
    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("simple regime: $what failed", e)
        }
    }

    /** During a hold a verdict waits until its network has held [RegimeHold.SETTLE_MS]: one gone again sooner changes nothing. */
    private suspend fun awaitSettled(owner: Session) {
        while (true) {
            if (owner.held == null) return
            val wait = RegimeHold.settleWaitMs(owner.heldArrivedMs, SystemClock.elapsedRealtime())
            if (wait <= 0) return
            delay(wait)
        }
    }

    /** The monitor's thread: the current network left a captive portal or became validated ([NetworkRecheck]). */
    private fun onRecheck(owner: Session, network: Network, trigger: NetworkRecheck.Trigger) = synchronized(lock) {
        if (session !== owner || owner.network != network) return@synchronized
        val running = owner.check?.isActive == true
        val now = SystemClock.elapsedRealtime()
        val since = owner.lastTriggerMs?.let { now - it }
        if (!NetworkRecheck.startsCheck(trigger, running, awaitingVerdict = owner.retries > 0, since)) return@synchronized
        owner.lastTriggerMs = now
        start(owner, network, trigger.text)
    }

    private fun onWarningOff(owner: Session) = synchronized(lock) {
        if (session === owner) stopWarning(owner)
    }

    private fun onRulesSyncRequested(owner: Session) = synchronized(lock) {
        if (session !== owner) return@synchronized
        forgetPollFacts(owner)
        owner.scope.launch(Dispatchers.IO) {
            AutoRegime.sync("mode applied")
            WhitelistZoneState.changed(app, currentNetwork(owner), fromWatcher = true)
        }
    }

    private fun onCheckRequested(owner: Session) = synchronized(lock) {
        if (session !== owner) return@synchronized
        forgetPollFacts(owner)
        val network = owner.network ?: return@synchronized Logs.i("simple regime: check asked for, no physical network to check")
        start(owner, network, "«Авто» or a configuration for whitelists chosen")
    }

    private fun onTimer(owner: Session) = synchronized(lock) {
        if (session !== owner) return@synchronized
        val network = owner.network ?: return@synchronized
        val cellular = SagerNet.connectivity.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        if (cellular) start(owner, network, "15-minute timer, mobile network")
    }

    /**
     * Every [HINT_POLL_MS]: the running managed auto-selector's state as AutoSelectorRuntime last read it from the core,
     * and a check when [SelectorHint] finds one due. Nothing more is read while the state hints nothing, or while this
     * run's result in this network answers the hint already; the database is read once and kept until an event that
     * may change it ([Session.pollFacts]): «Авто» on an ordinary server, its usual state, hints every poll.
     */
    private fun onSelectorPoll(owner: Session) {
        if (session !== owner) return
        val network = owner.network ?: return
        val status = AutoSelectorStatus.parse(AutoSelectorRuntime.statusJson(false))
        val signal = SelectorHint.signal(status)
        val handle = network.networkHandle
        // Seen with the screen off too: the check may wait for the screen, the return must not be missed.
        if (signal == SelectorHint.Reason.WHITELIST_TIER || signal == SelectorHint.Reason.ORDINARY_TIER) {
            val seen = SelectorHint.TierSeen(handle, status.selectorId, signal)
            if (SelectorHint.returned(owner.lastTier, seen)) owner.returned = handle to SystemClock.elapsedRealtime()
            owner.lastTier = seen
        }
        if (signal == null || !SagerNet.power.isInteractive) return
        if (SelectorHint.answered(signal, owner.lastResult?.takeIf { it.network == handle }?.regime)) return
        val now = SystemClock.elapsedRealtime()
        // What memory alone refuses reads neither the database nor the system.
        if (synchronized(lock) { SelectorHint.refused(owner.check?.isActive == true, owner.hintsInRow, now, owner.lastCheckMs) }) return
        // A change meanwhile ([forgetPollFacts]) makes what was read here stale: this poll then decides nothing.
        val (epoch, kept) = synchronized(lock) { owner.pollFactsEpoch to owner.pollFacts }
        val facts = kept?.takeIf { it.network == handle && it.selectorId == status.selectorId } ?: run {
            val read = PollFacts(
                network = handle,
                selectorId = status.selectorId,
                managed = TrafficModes.managedIds(),
                mode = if (TrafficModes.isModeStored()) TrafficModes.mode() else null,
                stored = RegimeStore.read()?.takeIf { it.network == handle },
            )
            synchronized(lock) { if (owner.pollFactsEpoch == epoch) owner.pollFacts = read }
            read
        }
        // Under [lock]. A mobile network only adds reasons, so what is refused as if mobile asks the system nothing.
        fun decide(cellular: Boolean) = SelectorHint.decide(
            SelectorHint.Input(
                status = status,
                autoId = facts.managed.auto,
                autoWhitelistId = facts.managed.autoWhitelist,
                mode = facts.mode,
                hasNetwork = true,
                cellular = cellular,
                screenOn = true,
                whitelistsDetected = facts.stored?.whitelistsIn(handle) == true,
                checkRunning = owner.check?.isActive == true,
                nowMs = now,
                lastCheckMs = owner.lastCheckMs,
                hintsInRow = owner.hintsInRow,
                normalDetected = facts.stored?.regime == Regime.NORMAL,
                returnedMs = owner.returned?.takeIf { it.first == handle }?.second,
            )
        )
        if (synchronized(lock) { decide(cellular = true) } == null) return
        val cellular = SagerNet.connectivity.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        synchronized(lock) {
            if (session !== owner || owner.network != network || owner.pollFactsEpoch != epoch) return
            val reason = decide(cellular) ?: return
            owner.hintsInRow++
            start(
                owner, network,
                "hint ${owner.hintsInRow}/${SelectorHint.MAX_IN_ROW} in this network: ${reason.text}, " +
                    "${status.membersAlive} of ${status.membersTotal} alive, tier ${status.selectedPriority}",
            )
        }
    }

    // ------------------------------------------------------------------------------------------------ checks

    /** Under [lock]: cancels the check in flight and starts the next one on [network]. */
    private fun start(owner: Session, network: Network, reason: String, retry: Boolean = false) {
        var mode: TrafficMode? = null
        val revision = try {
            mode = if (TrafficModes.isModeStored()) TrafficModes.mode() else null
            TrafficModes.modeRevision()
        } catch (e: Exception) {
            Logs.w(e)
            -1L
        }
        val ticket = gate.begin(network.networkHandle, revision, mode)
        if (!retry) owner.lastCheckMs = SystemClock.elapsedRealtime()
        cancelRetry(owner)
        owner.check?.cancel()
        owner.checkNetwork = network.networkHandle
        owner.check = owner.scope.launch { run(owner, network, ticket, reason) }
    }

    private suspend fun run(
        owner: Session,
        network: Network,
        ticket: ProbeGate.Ticket<Long>,
        reason: String,
    ) {
        val tag = "check #${ticket.generation} on network ${ticket.network}"
        try {
            // Every check, not only the one of a network change: a check asked for (or timed) right after a change can
            // replace the change's own check before it ran, and the old network's result must not outlive it. A result
            // of this very network is kept.
            // The regime the traffic mode followed so far, also on the network before, for the telemetry's
            // regime_change (read before it is forgotten: normal on one network and normal on the next is no change).
            val previous = owner.applied ?: runCatching { RegimeStore.read()?.regime?.key }.getOrNull() ?: "none"
            // During a hold the result of the network before stays; the hold forgets it in its own time ([hold]).
            if (owner.held == null) forgetOtherNetwork(owner, ticket.network) { gate.isLatest(ticket) }
            val mode = if (TrafficModes.isModeStored()) TrafficModes.mode() else null
            // Outside «Авто» a check only serves the hint about a configuration for whitelists.
            val use = WhitelistZoneState.use()
            if (mode != TrafficMode.AUTO && use == null) {
                Logs.i(
                    "simple regime: $tag ($reason) skipped: the mode is «${mode?.key ?: "not chosen"}», not «Авто», " +
                        "and no configuration for whitelists is in effect"
                )
                updateWarning(owner, ticket.network)
                return
            }
            Logs.i("simple regime: $tag ($reason) started")
            var result = NetworkProber.probe(network, SimpleConfigRepo.current(), stopAtNormal = true)
            Logs.i("simple regime: $tag: ${result.summary()} in ${result.elapsedMs} ms -> ${result.regime.key}")
            // A network that went away during the check leaves partial answers, which can read as whitelists (some
            // allowed addresses answered before the drop, nothing after). Such a result, and whitelists with an
            // allowed address missing, get a second look a moment later; a network change meanwhile cancels it.
            if (result.inconclusive || result.partial) {
                Logs.i("simple regime: $tag: ${if (result.inconclusive) "inconclusive" else "partial"}, checking again in ${RECHECK_DELAY_MS} ms")
                delay(RECHECK_DELAY_MS)
                result = NetworkProber.probe(network, SimpleConfigRepo.current(), stopAtNormal = true)
                Logs.i("simple regime: $tag (second look): ${result.summary()} in ${result.elapsedMs} ms -> ${result.regime.key}")
                if (result.inconclusive) {
                    Logs.i("simple regime: $tag: the network went away during the check, the traffic mode stays as it is")
                    return retryLater(owner, network, ticket, "after the network went away")
                }
            }
            val regime = result.regime
            if (regime == Regime.NO_INTERNET) {
                remember(owner, ticket, regime)
                Logs.i("simple regime: $tag: no internet, the traffic mode stays as it is")
                return retryLater(owner, network, ticket, "after no internet")
            }
            synchronized(lock) { if (gate.isLatest(ticket)) owner.retries = 0 }
            awaitSettled(owner)
            // Once stored, the result is put into effect even if a network change cancels this check meanwhile.
            val (verdict, change) = withContext(NonCancellable) {
                val applied = TrafficModeApplier.applyRegime(app, RegimeRecord(regime, ticket.network)) { m, rev ->
                    gate.verdict(ticket, currentNetwork(owner), m, rev)
                }
                // The result in effect without a rebuild; a core about to be reloaded takes it when it starts.
                if (applied.first == ProbeGate.Verdict.ACCEPTED) {
                    synchronized(lock) { afterStored(owner, ticket.network) }
                    AutoRegime.sync("$tag: ${regime.key}")
                }
                applied
            }
            when (verdict) {
                ProbeGate.Verdict.ACCEPTED -> {
                    Logs.i("simple regime: $tag: ${regime.key} applied (service change: ${change.name.lowercase()})")
                    owner.applied = regime.key
                    remember(owner, ticket, regime)
                    if (regime.key != previous) synchronized(lock) { owner.hintsInRow = 0 }
                    ConnectionTelemetry.onRegimeChanged(previous, regime.key)
                    updateWarning(owner, ticket.network)
                    WhitelistZoneState.changed(app, ticket.network, fromWatcher = true)
                }

                ProbeGate.Verdict.SUPERSEDED ->
                    Logs.i("simple regime: $tag: result ${regime.key} discarded, a newer check replaced it")

                ProbeGate.Verdict.OTHER_NETWORK ->
                    Logs.i("simple regime: $tag: result ${regime.key} discarded, the physical network changed")

                ProbeGate.Verdict.MODE_CHANGED ->
                    Logs.i("simple regime: $tag: result ${regime.key} discarded, the mode was changed by the user")
            }
            oweReload(owner, change)
        } catch (e: CancellationException) {
            Logs.i("simple regime: $tag cancelled, its result is discarded")
            throw e
        } catch (e: Exception) {
            Logs.w("simple regime: $tag failed", e)
        }
    }

    /**
     * After the latest check of the current [network] ended without a verdict: the same network is checked again after
     * [NetworkRecheck.retryDelayMs], at most [NetworkRecheck.MAX_RETRIES] times in a row; then only the usual reasons.
     */
    private fun retryLater(owner: Session, network: Network, ticket: ProbeGate.Ticket<Long>, after: String) =
        synchronized(lock) {
            if (session !== owner || owner.network != network || !gate.isLatest(ticket)) return@synchronized
            val retry = owner.retries + 1
            val wait = NetworkRecheck.retryDelayMs(retry) ?: return@synchronized Logs.i(
                "simple regime: no more retries in network ${ticket.network} ($after), checks wait for the usual reasons"
            )
            owner.retries = retry
            val reason = "retry $retry/${NetworkRecheck.MAX_RETRIES} $after"
            Logs.i("simple regime: $reason in network ${ticket.network} in $wait ms")
            cancelRetry(owner)
            owner.retry = owner.scope.launch {
                delay(wait)
                synchronized(lock) {
                    // Cancelled under the lock by a new check, a network change or the stop: a late wake-up does nothing.
                    // The retry belongs to the checked network only, never to the one after it.
                    if (!isActive || session !== owner || currentNetwork(owner) != ticket.network) return@launch
                    owner.retry = null
                    start(owner, network, reason, retry = true)
                }
            }
        }

    /** Under [lock]: a retry waiting is not needed any more. */
    private fun cancelRetry(owner: Session) {
        owner.retry?.cancel()
        owner.retry = null
    }

    /**
     * A new physical network: a result of another network no longer counts (traffic-modes "Моменты проверки белых
     * списков"), so «Авто» routes like «Умный» until this network's check has a result. [valid] (asked inside the
     * write's transaction, without [lock]) says whether the caller still speaks for [network].
     */
    private suspend fun forgetOtherNetwork(owner: Session, network: Long, valid: () -> Boolean) {
        val stored = RegimeStore.read()
        if (stored?.network == network) return
        val (verdict, change) = TrafficModeApplier.applyRegime(app, RegimeRecord(null, network)) { _, _ ->
            // A result of [network] stored meanwhile (the check's, after a hold ran out) is never overwritten.
            if (valid() && RegimeStore.read()?.network != network) ProbeGate.Verdict.ACCEPTED else ProbeGate.Verdict.SUPERSEDED
        }
        if (verdict == ProbeGate.Verdict.ACCEPTED) {
            AutoRegime.sync("network $network not checked yet")
            // The mode card follows the rules even when this network's check ends without a result.
            WhitelistZoneState.changed(app, network, fromWatcher = true)
        }
        if (verdict == ProbeGate.Verdict.ACCEPTED && stored != null) {
            Logs.i(
                "simple regime: physical network $network, the result of network ${stored?.network ?: "-"} " +
                    "(${stored?.regime?.key ?: "none"}) no longer applies (service change: ${change.name.lowercase()})"
            )
        }
        oweReload(owner, change)
    }

    /**
     * The check of [ticket] found [regime] in its network ([currentNetworkResult]). One accepted was stored as well:
     * the database's answer [onSelectorPoll] kept is out of date. [Regime.NO_INTERNET] changes nothing stored. A newer
     * check began meanwhile: an accepted result is still the one stored until that check has its own, so nothing is
     * known in memory now.
     */
    private fun remember(owner: Session, ticket: ProbeGate.Ticket<Long>, regime: Regime) = synchronized(lock) {
        if (session !== owner) return@synchronized
        val stored = regime != Regime.NO_INTERNET
        if (gate.isLatest(ticket)) {
            owner.lastResult = RegimeRecord(regime, ticket.network)
            owner.lastResultAtMs = SystemClock.elapsedRealtime()
        } else if (stored) {
            owner.lastResult = null
        }
        if (stored) forgetPollFacts(owner)
    }

    /** Under [lock]: the stored mode or result may have changed, [onSelectorPoll] reads the database again. */
    private fun forgetPollFacts(owner: Session) {
        owner.pollFacts = null
        owner.pollFactsEpoch++
    }

    // ------------------------------------------------------------------------------------------------ warning

    /**
     * After a check of [network] (also one skipped for want of a reason to check): a configuration for whitelists in a
     * network found without them starts the notification (traffic-modes «Подсказка вне зоны белых списков»), anything
     * else takes it away. A notification already repeating keeps its rhythm: the same finding sounds no second time.
     */
    private fun updateWarning(owner: Session, network: Long) {
        val use = try {
            WhitelistZoneState.warning(network)
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
        synchronized(lock) {
            // Before Connected nothing warns (also a start that fails); [serviceStarted] looks again then.
            if (session !== owner || owner.network?.networkHandle != network || !owner.connected) return
            if (use == null) return stopWarning(owner)
            if (owner.warning?.isActive == true) return
            Logs.i("simple wl zone: configuration for whitelists (${use.name.lowercase()}) in network $network without whitelists")
            owner.warning = owner.scope.launch { remind(owner, network) }
        }
    }

    /**
     * Posts the notification now and again every [REMIND_INTERVAL_MS] while the warning holds in [network]: the user
     * may have switched in the meantime, which ends it.
     */
    private suspend fun remind(owner: Session, network: Long) {
        while (true) {
            val use = try {
                WhitelistZoneState.warning(network.takeIf { currentNetwork(owner) == it })
            } catch (e: Exception) {
                Logs.w(e)
                null
            }
            if (use == null) {
                Logs.i("simple wl zone: nothing to warn about in network $network any more, the notification goes")
                WhitelistZoneNotifications.cancel(app)
                return
            }
            WhitelistZoneNotifications.show(app, use)
            delay(REMIND_INTERVAL_MS)
        }
    }

    /** Under [lock]: ends the repeating notification and takes it away. */
    private fun stopWarning(owner: Session) {
        val job = owner.warning ?: return
        owner.warning = null
        job.cancel()
        WhitelistZoneNotifications.cancel(app)
    }

    /**
     * Without [lock]: TrafficModeApplier asks this inside its database transaction, while an event holding [lock] may
     * be reading the database.
     */
    private fun currentNetwork(owner: Session): Long? =
        if (session === owner) owner.network?.networkHandle else null

    /**
     * Puts a changed routing into effect: a connected service reloads at once. One that is connecting or restarting
     * is not reloaded then (a reload while it connects can leave it without its VPN interface and stop it); it is
     * awaited until Connected and reloaded only if the core it started does not run the routing and server now stored.
     */
    private fun oweReload(owner: Session, change: ServiceChange) {
        // Nothing changed here, but the UI process may have written the same choice before and never reloaded.
        if (change == ServiceChange.NONE) return verifyLater(owner, "after a network check")
        synchronized(lock) {
            if (session !== owner) return
            if (DataStore.serviceState == BaseService.State.Connected && owner.pendingReload?.isActive != true) {
                SagerNet.reloadService()
                return
            }
            if (owner.pendingReload?.isActive == true) return
            Logs.i("simple regime: the service is not connected, the new routing waits for it")
            owner.pendingReload = owner.scope.launch {
                var waited = 0L
                while (DataStore.serviceState != BaseService.State.Connected) {
                    if (waited >= CONNECT_WAIT_MS) return@launch Logs.i("simple regime: the service did not connect, no reload")
                    delay(POLL_MS)
                    waited += POLL_MS
                }
                if (RunningCore.mismatch() != null) {
                    Logs.i("simple regime: the connected core runs another routing than the network's, reload")
                    SagerNet.reloadService()
                }
            }
        }
    }

    /**
     * proxy-connection «UI process binding», the safety net in `:bg`: once the service has been connected for
     * [VERIFY_STEADY_MS] without a restart (so a reload the UI process sent itself goes first), the running core is
     * compared with the stored server and routing ([RunningCore]) and reloaded only if they differ — once per choice
     * ([Session.verifyGuard]), so a reload that cannot bring it never loops. One comparison waits at a time; a
     * restart meanwhile makes it wait for the next steady core. Gives up after [CONNECT_WAIT_MS] without one.
     */
    private fun verifyLater(owner: Session, reason: String) = synchronized(lock) {
        if (session !== owner || owner.verify?.isActive == true) return@synchronized
        owner.verify = owner.scope.launch(Dispatchers.IO) {
            try {
                val deadline = SystemClock.elapsedRealtime() + CONNECT_WAIT_MS
                while (true) {
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        return@launch Logs.i("simple regime: check of the running core ($reason): not connected, none")
                    }
                    if (DataStore.serviceState != BaseService.State.Connected || owner.pendingReload?.isActive == true) {
                        delay(POLL_MS)
                        continue
                    }
                    val starts = TrafficModeApplier.serviceStarts()
                    delay(VERIFY_STEADY_MS)
                    if (DataStore.serviceState == BaseService.State.Connected && TrafficModeApplier.serviceStarts() == starts) break
                }
                val target = RunningCore.target()
                val mismatch = RunningCore.mismatch(DataStore.currentProfile, DataStore.runningRouteId, target.selected, target.route)
                if (mismatch == null) {
                    owner.verifyGuard.settled()
                    return@launch
                }
                if (!owner.verifyGuard.admit(target)) {
                    return@launch Logs.w(
                        "simple regime: the running core still differs from the choice ($mismatch, server " +
                            "${target.selected}) after a reload for it; not reloaded again"
                    )
                }
                Logs.i(
                    "simple regime: the running core (server ${DataStore.currentProfile}, routing " +
                        "${DataStore.runningRouteId}) differs from the choice (server ${target.selected}, routing " +
                        "${target.route}) ($reason), reload"
                )
                SagerNet.reloadService()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    private fun register(receiver: BroadcastReceiver) {
        val filter = IntentFilter(ACTION_CHECK).apply {
            addAction(ACTION_WARNING_OFF)
            addAction(ACTION_VERIFY)
            addAction(ACTION_SYNC_RULES)
        }
        val permission = "${app.packageName}.SERVICE"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, permission, null, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter, permission, null)
        }
    }
}
