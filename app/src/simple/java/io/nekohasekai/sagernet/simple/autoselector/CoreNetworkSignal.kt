package io.nekohasekai.sagernet.simple.autoselector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.throneproj.mobile.Mobile

/**
 * Android's word on the physical network and on sleep for the core's own auto-select (Crown#153, ADR 0013 of
 * FolkiDevv/CrownDesktop; SagerNet's `:bg` start, touch point 39). Without it the core takes every interface update of
 * sing-box for a new network and never for a lost one: while the network is gone it keeps the failed checks, and after
 * it returns «Авто» starts from false failures.
 *
 * The network is DefaultNetworkListener's (never the VPN itself), as an inline listener: a loss goes to the core at
 * once, a new network once a box's sing-box has its interface ([interfaceReady], see [NetworkSignal]). The core returns
 * at once and delivers the events on a goroutine of its own. Installed once per `:bg` process for its lifetime: the
 * core's source is process-wide, and a box started later subscribes to it.
 */
object CoreNetworkSignal {

    private val signal = NetworkSignal(
        object : NetworkSignal.Core {
            override fun setDefaultNetwork(handle: Long, place: String) = Mobile.setDefaultNetwork(handle, place)
            override fun deviceWoke() = Mobile.deviceWoke()
        },
        NetworkSignal.WOKE_AFTER_SLEEP_MS,
        sleptMs(),
    )

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> signal.asleep(sleptMs())
                Intent.ACTION_SCREEN_ON -> awake("screen on")
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    val power = context.getSystemService(PowerManager::class.java)
                    if (power != null && !power.isDeviceIdleMode) awake("Doze over")
                }
            }
        }
    }

    private var installed = false

    /** In the `:bg` process, where the core runs. Only the first call does anything. */
    fun install(context: Context) {
        synchronized(this) {
            if (installed) return
            installed = true
        }
        val app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 23) addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching { ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onFailure { Logs.w("[Auto selector] no sleep signal for the core", it) }
        // Registering the network callback is a binder call: off the caller's thread, as SagerNet's own listener.
        runOnDefaultDispatcher {
            DefaultNetworkListener.startInline(this@CoreNetworkSignal) { network ->
                val handle = network?.networkHandle ?: 0L
                // Android names the same network again on every capability change: only another one starts a wait.
                val since = runCatching { signal.default(handle) }.onFailure { Logs.w(it) }.getOrNull()
                if (network != null && since != null) tell(network, since, NetworkSignal.READY_WAIT_MS)
            }
        }
    }

    /**
     * NativeInterface's default interface monitor (touch point 39): a box's sing-box now dials through [network]'s
     * interface, so the core's checks in that network can start.
     */
    @JvmStatic
    fun interfaceReady(network: Network) {
        val since = signal.generationOf(network.networkHandle)
        // sing-box applies the interface on its own goroutines after updateDefaultInterface returns: checks the core
        // started at once still failed on the emulator (1 of 2 airplane-mode returns).
        tell(network, since, NetworkSignal.SETTLE_MS)
    }

    /**
     * Tells the core of [network] in [afterMs], and looks at its name [again] once the core heard of it. Off the main
     * thread: the name is a binder call.
     */
    private fun tell(network: Network, since: Long?, afterMs: Long, again: List<Long> = NetworkSignal.NAME_AGAIN_MS) {
        timer.postDelayed({
            runOnDefaultDispatcher {
                runCatching {
                    val arrived = signal.interfaceReady(network.networkHandle, since, placeOf(network))
                    if (arrived) again.forEach { tell(network, since, it, emptyList()) }
                }.onFailure { Logs.w(it) }
            }
        }, afterMs)
    }

    /** [NetworkPlace] of [network] as Android describes it now, "" when it does not. */
    private fun placeOf(network: Network): String = runCatching {
        val link = SagerNet.connectivity.getLinkProperties(network) ?: return ""
        val capabilities = SagerNet.connectivity.getNetworkCapabilities(network) ?: return ""
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return ""
        NetworkPlace.of(
            cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            interfaceName = link.interfaceName.orEmpty(),
            gateways = link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway },
            addresses = link.linkAddresses.map { it.address to it.prefixLength },
        )
    }.onFailure { Logs.w(it) }.getOrDefault("")

    private val timer by lazy { Handler(Looper.getMainLooper()) }

    private fun awake(why: String) {
        runCatching { signal.awake(sleptMs()) }
            .onSuccess { slept -> if (slept != null) Logs.i("[Auto selector] $why after ${slept / 1000} s of sleep: the core rechecks the servers") }
            .onFailure { Logs.w(it) }
    }

    /** Deep sleep since boot. */
    private fun sleptMs() = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
}
