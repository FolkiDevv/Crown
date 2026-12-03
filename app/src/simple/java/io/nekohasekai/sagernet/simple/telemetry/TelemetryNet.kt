package io.nekohasekai.sagernet.simple.telemetry

import android.net.Network
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.getSystemService
import io.nekohasekai.sagernet.SagerNet

/**
 * Reads [NetContext] on the device, in any process, with the permissions the app already has (ACCESS_NETWORK_STATE;
 * the telephony values used need none).
 *
 * The network is the PHYSICAL one: `SagerNet.underlyingNetwork`, which UI and `:bg` keep from DefaultNetworkListener (a
 * request without the VPN capability, so never Crown's own tunnel). Before its first callback (a just-started process)
 * and in `:watch`, which keeps none, the process's active network stands in; when that is a VPN, its own transport is
 * dropped: from Android 9 a VPN's capabilities carry its underlying network's transports, so the type is still right,
 * and a VPN with none of them is `none` (offline under the tunnel); on Android 7-8 it is `other`, never `vpn`.
 *
 * MCC-MNC comes from the TelephonyManager of the network's SIM: the network's code only for `cellular`, the SIM's only
 * when that network roams. Each read is a few binder calls, so it is done per event and never on the main thread:
 * [now] returns null there and the telemetry thread stamps the event before its insert ([TelemetryQueue.recordNow]).
 */
object TelemetryNet {

    /** The context now, or null on the main thread (stamped later on the telemetry thread). Never throws. */
    @JvmStatic
    fun now(): NetContext? = if (Looper.myLooper() == Looper.getMainLooper()) null else read()

    /** The context now, on any thread (a crash handler writing its file). Never throws; unknown is `other`. */
    @JvmStatic
    fun read(): NetContext = try {
        contextOf(SagerNet.underlyingNetwork ?: SagerNet.connectivity.activeNetwork)
    } catch (e: Throwable) {
        Log.w(TelemetryQueue.TAG, "telemetry network context not read", e)
        NetContext(NetContext.OTHER)
    }

    private fun contextOf(network: Network?): NetContext {
        if (network == null) return NetContext.NO_NETWORK
        // A network lost meanwhile has no capabilities: there is none now.
        val caps = SagerNet.connectivity.getNetworkCapabilities(network) ?: return NetContext.NO_NETWORK
        val telephony by lazy(LazyThreadSafetyMode.NONE) { telephony(caps) }
        return NetContext.of(
            present = true,
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            offlineVpn = offlineVpn(caps),
            networkOperator = { runCatching { telephony?.networkOperator }.getOrNull() },
            simOperator = { runCatching { telephony?.simOperator }.getOrNull() },
            roaming = { runCatching { telephony?.isNetworkRoaming }.getOrNull() == true },
        )
    }

    /**
     * A VPN that shows no physical network: from Android 9 a VPN's capabilities carry its underlying network's
     * transports, so none left means the phone is offline under Crown's (or another) tunnel. Bluetooth, Wi-Fi Aware
     * and LoWPAN count as physical (they are `other`); Android 7-8 VPNs carry nothing and stay `other`.
     */
    private fun offlineVpn(caps: NetworkCapabilities): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_LOWPAN) &&
            !caps.hasTransport(TRANSPORT_USB)

    /** NetworkCapabilities.TRANSPORT_USB (API 31); an older system has no such transport and answers false. */
    private const val TRANSPORT_USB = 8

    /**
     * The TelephonyManager of the SIM behind this cellular network (Android 11+: the network names it; with auto data
     * switch it may not be the default data SIM), else of the default data SIM (dual-SIM phones), else the default one.
     */
    private fun telephony(caps: NetworkCapabilities): TelephonyManager? {
        val base = SagerNet.application.getSystemService<TelephonyManager>() ?: return null
        val network = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
        } else {
            null
        }
        val data = network?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
            ?: SubscriptionManager.getDefaultDataSubscriptionId()
        if (data == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return base
        return runCatching { base.createForSubscriptionId(data) }.getOrDefault(base)
    }
}
