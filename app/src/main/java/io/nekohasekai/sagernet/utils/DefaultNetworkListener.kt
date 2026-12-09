package io.nekohasekai.sagernet.utils

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.simple.net.NetworkFanout
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import moe.matsuri.nb4a.GoRefKey
import java.net.UnknownHostException

object DefaultNetworkListener {
    // Crown (touch point 35, #131): each listener runs on its own coroutine on Dispatchers.IO, in event order; start/stop
    // and the system callbacks never wait for a listener, and no listener runs on the main thread (see NetworkFanout).
    private val fanout = NetworkFanout<Network>(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("DefaultNetworkListener")),
        register = { register() },
        unregister = { unregister() },
        label = { key ->
            if (key is GoRefKey) "box${key.refnum}" else key.javaClass.simpleName.ifEmpty { key.javaClass.name }
        },
        clock = SystemClock::elapsedRealtime,
        log = object : NetworkFanout.Log {
            override fun info(message: String) = Logs.i(message)
            override fun debug(message: String) = Logs.d(message)
            override fun warn(message: String, error: Throwable?) =
                if (error == null) Logs.w(message) else Logs.w(message, error)
        },
    )

    /** Returns once this listener has had the known network (at once when none is known); never waits for others. */
    suspend fun start(key: Any, listener: suspend (Network?) -> Unit) {
        // Wait for the first callback, or a test box created meanwhile may get default=nil from the Go monitor
        // and its first dial fails before updateDefaultInterface(wlan0, index).
        fanout.start(key, listener).await()
    }

    /**
     * For a listener that only stores the network: it runs at once, ahead of every [start] listener, so a listener that
     * writes the same store and reads it back (the service's setUnderlyingNetworks) never finds an older network there.
     */
    fun startInline(key: Any, listener: (Network?) -> Unit) = fanout.startInline(key, listener)

    suspend fun get() = if (fallback) @TargetApi(23) {
        SagerNet.connectivity.activeNetwork
            ?: throw UnknownHostException() // failed to listen, return current if available
    } else fanout.awaitNetwork().await()

    /** The listener gets no more events; does not wait for a callback in progress. */
    fun stop(key: Any) = fanout.stop(key)

    // NB: below API 26 this runs on ConnectivityThread; 26+ dispatches through the callbackHandler given to register
    // onto a dedicated worker thread (dispatching to the main thread through mainHandler once blocked the UI
    // for seconds with several test listeners and onCapabilitiesChanged storms)
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Logs.d("DefaultNetworkListener onAvailable enter network=$network thread=${Thread.currentThread().name}")
            fanout.put(network)
        }

        override fun onCapabilitiesChanged(
            network: Network, networkCapabilities: NetworkCapabilities
        ) { // it's a good idea to refresh capabilities
            // Storm source: debug per event (info would flood the log)
            Logs.d("DefaultNetworkListener onCapabilitiesChanged enter network=$network thread=${Thread.currentThread().name}")
            fanout.update(network)
        }

        override fun onLost(network: Network) {
            Logs.d("DefaultNetworkListener onLost enter network=$network thread=${Thread.currentThread().name}")
            fanout.lost(network)
        }
    }

    @Volatile
    private var fallback = false
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        if (Build.VERSION.SDK_INT == 23) {  // workarounds for OEM bugs
            removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }.build()
    private val callbackThread = HandlerThread("DefaultNetworkListener").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() {
        try {
            fallback = false
            when (Build.VERSION.SDK_INT) {
                in 31..Int.MAX_VALUE -> @TargetApi(31) {
                    SagerNet.connectivity.registerBestMatchingNetworkCallback(
                        request, Callback, callbackHandler
                    )
                }
                in 28 until 31 -> @TargetApi(28) {  // we want REQUEST here instead of LISTEN
                    SagerNet.connectivity.requestNetwork(request, Callback, callbackHandler)
                }
                in 26 until 28 -> @TargetApi(26) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(Callback, callbackHandler)
                }
                in 24 until 26 -> @TargetApi(24) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(Callback)
                }
                else -> {
                    SagerNet.connectivity.requestNetwork(request, Callback)
                    // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
            fallback = true
        }
    }

    private fun unregister() = SagerNet.connectivity.unregisterNetworkCallback(Callback)
}
