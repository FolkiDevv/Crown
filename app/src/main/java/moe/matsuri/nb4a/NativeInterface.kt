package moe.matsuri.nb4a

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import go.Seq
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.simple.guard.OwnerGuard
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.nekohasekai.sagernet.utils.PackageCache
import io.nekohasekai.sagernet.utils.WifiStateAccess
import io.throneproj.mobile.ConnectionOwner
import io.throneproj.mobile.InterfaceUpdateListener
import io.throneproj.mobile.LocalDNSTransport
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.NetworkInterfaceIterator
import io.throneproj.mobile.PlatformInterface
import io.throneproj.mobile.StringIterator
import io.throneproj.mobile.TunOptions
import io.throneproj.mobile.WIFIState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import moe.matsuri.nb4a.net.LocalResolverImpl
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.WeakHashMap
import io.throneproj.mobile.NetworkInterface as CoreNetworkInterface
import io.throneproj.mobile.Notification as CoreNotification

// Crown (#131): the box waits this long for its first default interface; a box listener's LinkProperties retry step.
private const val START_MONITOR_WAIT_MS = 3_000L
private const val RETRY_DELAY_MS = 100L

class NativeInterface : PlatformInterface {

    override fun localDNSTransport(): LocalDNSTransport? = try {
        LocalResolverImpl
    } catch (_: Throwable) {
        null
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    // Test boxes run in this process while no VPN service exists; their sockets then take the plain
    // dial path, which is what those tests want, so a missing service is not an error.
    override fun autoDetectInterfaceControl(fd: Int) {
        DataStore.vpnService?.protect(fd)
    }

    override fun openTun(options: TunOptions): Int {
        val service = DataStore.vpnService ?: error("android: no VpnService")
        return service.openTun(options)
    }

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("android: connection owner lookup requires API 29")
        }
        val uid = SagerNet.connectivity.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        // Crown (touch point 44): the core refuses a connection without a named owner (OwnerGuard).
        val systemDns = DataStore.vpnService?.systemDns
        if (uid == Process.INVALID_UID) {
            if (systemDns?.allows(ipProtocol, destinationAddress, destinationPort) != true) error("android: connection owner not found")
            return owner(Process.ROOT_UID)
        }
        systemDns?.onOwner(uid, destinationAddress, destinationPort)
        return owner(uid)
    }

    private fun owner(uid: Int) = ConnectionOwner().apply {
        userId = uid
        setAndroidPackageNames(OwnerGuard.names(uid, packageNamesOf(uid)).toStringIterator())
    }

    // Below API 29 the core finds the owner's uid through procfs and asks for its packages here.
    override fun packageNamesByUid(uid: Int): StringIterator = packageNamesOf(uid).toStringIterator()

    private fun packageNamesOf(uid: Int): List<String> {
        if (uid % PackageCache.PER_USER_RANGE <= 1000) return listOf("android")
        return PackageCache.snapshot().packagesOf(uid)
    }

    // Registered synchronously so DefaultInterface() is populated before the box's first dial. Crown (#131): the wait
    // covers this box's own first update only, and is bounded: the box starts without it rather than hang.
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val updated = runBlocking {
            withTimeoutOrNull(START_MONITOR_WAIT_MS) {
                DefaultNetworkListener.start(defaultInterfaceMonitorKey(listener)) { network ->
                    checkDefaultInterfaceUpdate(listener, network)
                }
            }
        }
        if (updated == null) {
            Logs.w(
                "startDefaultInterfaceMonitor: no default interface after ${START_MONITOR_WAIT_MS}ms, " +
                    "the box starts without it and gets it when the update finishes"
            )
        }
    }

    // Crown (#131): does not wait for any listener, its own callback in progress included.
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        DefaultNetworkListener.stop(defaultInterfaceMonitorKey(listener))
    }

    private class IfaceReportState {
        var name: String? = null
        var index: Int = Int.MIN_VALUE
        var network: Network? = null
        var isExpensive: Boolean = false

        // Survives clearInterface: the first network after a loss is a switch too, only the very first report is not.
        var reported = false
    }

    private val ifaceReportStates = Collections.synchronizedMap(
        WeakHashMap<InterfaceUpdateListener, IfaceReportState>()
    )

    @Volatile
    private var lastResetNetwork: Network? = null

    private fun reportState(listener: InterfaceUpdateListener): IfaceReportState =
        synchronized(ifaceReportStates) {
            ifaceReportStates.getOrPut(listener) { IfaceReportState() }
        }

    private suspend fun clearInterface(listener: InterfaceUpdateListener, state: IfaceReportState) {
        // A stopped listener's callback never reports to its closed box (stop does not wait for it).
        currentCoroutineContext().ensureActive()
        state.name = null
        state.index = Int.MIN_VALUE
        state.network = null
        state.isExpensive = false
        listener.updateDefaultInterface("", -1, false, false)
    }

    private suspend fun checkDefaultInterfaceUpdate(listener: InterfaceUpdateListener, network: Network?) {
        val state = reportState(listener)
        if (network == null) {
            clearInterface(listener, state)
            return
        }
        // LinkProperties / NetworkInterface may lag behind the callback briefly. Crown (#131): delay, not Thread.sleep, so a
        // stop cancels the wait.
        repeat(10) {
            val linkProperties = SagerNet.connectivity.getLinkProperties(network)
            if (linkProperties == null) {
                delay(RETRY_DELAY_MS)
                return@repeat
            }
            val interfaceIndex = try {
                NetworkInterface.getByName(linkProperties.interfaceName).index
            } catch (e: Exception) {
                delay(RETRY_DELAY_MS)
                return@repeat
            }
            val capabilities = SagerNet.connectivity.getNetworkCapabilities(network)
            val isExpensive = capabilities?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } ?: false
            val sameInterface = state.name == linkProperties.interfaceName && state.index == interfaceIndex &&
                state.network == network
            // Capability-change storms repeat the same interface; skip them without a JNI round trip. A metering change
            // alone (a Wi-Fi marked metered) is still reported so the core re-reads its interfaces, but is no switch.
            if (sameInterface && state.isExpensive == isExpensive) return
            currentCoroutineContext().ensureActive()
            val changed = !sameInterface && state.reported
            state.reported = true
            state.name = linkProperties.interfaceName
            state.index = interfaceIndex
            state.network = network
            state.isExpensive = isExpensive
            listener.updateDefaultInterface(linkProperties.interfaceName, interfaceIndex, isExpensive, false)
            // Crown (touch point 39): the core's own auto-select may check servers in this network now.
            io.nekohasekai.sagernet.simple.autoselector.CoreNetworkSignal.interfaceReady(network)
            if (changed) onDefaultInterfaceChanged(network)
            return
        }
        Logs.w("checkDefaultInterfaceUpdate exhausted retries for $network")
        clearInterface(listener, state)
    }

    // Every box in this process has its own listener, so the user's "reset on network change"
    // switch is applied once per new network to the running VPN instance only.
    private fun onDefaultInterfaceChanged(network: Network) {
        if (!DataStore.networkChangeResetConnections) return
        // Crown (#131): the boxes' listeners run concurrently now; one of them takes the reset.
        synchronized(this) {
            if (lastResetNetwork == network) return
            lastResetNetwork = network
        }
        DataStore.baseService?.data?.proxy?.boxOrNull?.resetNetwork()
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        @Suppress("DEPRECATION") val networks = SagerNet.connectivity.allNetworks
        val networkInterfaces = NetworkInterface.getNetworkInterfaces().toList()
        val interfaces = mutableListOf<CoreNetworkInterface>()
        for (network in networks) {
            val linkProperties = SagerNet.connectivity.getLinkProperties(network) ?: continue
            val networkCapabilities = SagerNet.connectivity.getNetworkCapabilities(network) ?: continue
            val networkInterface = networkInterfaces.find { it.name == linkProperties.interfaceName } ?: continue
            val boxInterface = CoreNetworkInterface()
            boxInterface.name = linkProperties.interfaceName
            boxInterface.index = networkInterface.index
            runCatching { boxInterface.mtu = networkInterface.mtu }
                .onFailure { Logs.w("failed to get mtu for interface ${boxInterface.name}: $it") }
            boxInterface.addresses = networkInterface.interfaceAddresses.map { it.toPrefix() }.toStringIterator()
            boxInterface.dnsServer = linkProperties.dnsServers.mapNotNull { it.hostAddress }.toStringIterator()
            boxInterface.gateway = linkProperties.routes.filter { it.isDefaultRoute }
                .mapNotNull { it.gateway?.hostAddress }.toStringIterator()
            boxInterface.type = when {
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Mobile.InterfaceTypeWIFI
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Mobile.InterfaceTypeCellular
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Mobile.InterfaceTypeEthernet
                else -> Mobile.InterfaceTypeOther
            }
            var dumpFlags = 0
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                dumpFlags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (networkInterface.isLoopback) dumpFlags = dumpFlags or OsConstants.IFF_LOOPBACK
            if (networkInterface.isPointToPoint) dumpFlags = dumpFlags or OsConstants.IFF_POINTOPOINT
            if (networkInterface.supportsMulticast()) dumpFlags = dumpFlags or OsConstants.IFF_MULTICAST
            boxInterface.flags = dumpFlags
            boxInterface.metered =
                !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            interfaces.add(boxInterface)
        }
        return InterfaceArray(interfaces.iterator())
    }

    private class InterfaceArray(
        private val iterator: Iterator<CoreNetworkInterface>,
    ) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): CoreNetworkInterface = iterator.next()
    }

    // Callbacks whose generated Java method declares no exception must never throw: gomobile does not check or
    // clear a Java exception for them, so it would stay pending on the Go-owned JNI thread.
    override fun readWIFIState(): WIFIState? = try {
        val (ssid, bssid) = WifiStateAccess.read(app)
        WIFIState(ssid, bssid)
    } catch (_: Throwable) {
        null
    }

    override fun clearDNSCache() {
    }

    override fun sendNotification(notification: CoreNotification) {
        val channel = notification.typeName.ifBlank { "core" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            SagerNet.notification.createNotificationChannel(
                NotificationChannel(channel, channel, NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val builder = NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_throne_tile)
            .setContentTitle(notification.title)
            .setContentText(listOf(notification.subtitle, notification.body).filter { it.isNotBlank() }.joinToString("\n"))
            .setAutoCancel(true)
        if (notification.openURL.isNotBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    app, 0, Intent(Intent.ACTION_VIEW, notification.openURL.toUri()),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
        SagerNet.notification.notify(notification.identifier, notification.typeID, builder.build())
    }

    override fun cancelNotification(identifier: String, typeID: Int) {
        SagerNet.notification.cancel(identifier, typeID)
    }

}

// gomobile wraps the same Go listener in a new proxy object on every call into Java (no equals/hashCode), so the proxy
// passed to closeDefaultInterfaceMonitor never matched the one passed to startDefaultInterfaceMonitor and every box left
// its listener registered. The proxy's refnum names the Go object; it stays the same while any proxy of it is alive,
// and DefaultNetworkListener keeps the start proxy until stop.
internal data class GoRefKey(val refnum: Int)

internal fun defaultInterfaceMonitorKey(listener: Any): Any {
    if (listener !is Seq.Proxy) return listener
    return try {
        // Declared on the generated proxy class (public in sagernet/gomobile, private in golang/mobile)
        GoRefKey(listener.javaClass.getDeclaredField("refnum").apply { isAccessible = true }.getInt(listener))
    } catch (e: ReflectiveOperationException) {
        Logs.w("no gomobile refnum on ${listener.javaClass.name}, network listeners will leak: $e")
        listener
    }
}

private fun Iterable<String>.toStringIterator(): StringIterator {
    val values = toList()
    return object : StringIterator {
        private val it = values.iterator()
        override fun hasNext(): Boolean = it.hasNext()
        override fun next(): String = it.next()
        override fun len(): Int = values.size
    }
}

private fun InterfaceAddress.toPrefix(): String {
    return if (address is Inet6Address) {
        "${Inet6Address.getByAddress(address.address).hostAddress}/${networkPrefixLength}"
    } else {
        "${address.hostAddress}/${networkPrefixLength}"
    }
}
