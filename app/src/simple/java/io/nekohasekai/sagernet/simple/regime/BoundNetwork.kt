package io.nekohasekai.sagernet.simple.regime

import android.net.Network
import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * HTTP through one physical [Network] (its socket factory and its DNS), past the VPN: the direct client of the network
 * check ([NetworkProber]), «Починка» and the telemetry sender (add-proactive-telemetry design D6: "Прямой клиент
 * выносится из `NetworkProber` в общий код"). It needs no SimpleConfig: the plain DNS servers to ask after the network's
 * own DNS are given by the caller (none for telemetry). Usable from UI and `:bg`: the app's uid owns the VPN and may bind
 * sockets to any network (issue #61), no `protect()` or `allowBypass`. Not under another app's VPN (issue #75: the
 * network's DNS then fails only after ~10 s); the caller decides that first.
 */
object BoundNetwork {

    private val counter = AtomicInteger()

    /** Lookups block; one that hangs keeps its thread until the system gives up on it, never a caller. */
    private val lookups = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "simple-probe-dns-${counter.incrementAndGet()}").apply { isDaemon = true }
    }

    /** A client bound to one network; [close] it when done or cancelled. */
    class NetworkClient internal constructor(val http: OkHttpClient, private val dns: FallbackDns) {
        /** Lookups still running stop asking and their sockets close, calls are cancelled, threads end. */
        fun close() {
            dns.close()
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    /**
     * A client from [base] whose requests go through [network] only. A name is looked up with the network's own DNS
     * (waiting [systemDnsWaitMs]), then with the plain DNS [servers] over the same network, [lookupBudgetMs] in all.
     */
    fun client(
        network: Network,
        base: OkHttpClient,
        servers: List<Pair<String, Int>> = emptyList(),
        systemDnsWaitMs: Long = NetworkProber.SYSTEM_DNS_WAIT_MS,
        lookupBudgetMs: Long = NetworkProber.LOOKUP_BUDGET_MS,
    ): NetworkClient {
        val dns = FallbackDns(network, servers, systemDnsWaitMs, lookupBudgetMs)
        // A dispatcher of its own: calls of a cancelled check never hold the threads of a later one.
        val http = base.newBuilder()
            .dispatcher(Dispatcher())
            .connectionPool(ConnectionPool())
            // Straight over [network]: never a system or VPN HTTP proxy (appendHttpProxy, a Wi-Fi proxy).
            .proxy(Proxy.NO_PROXY)
            .socketFactory(network.socketFactory)
            .dns(dns)
            .build()
        return NetworkClient(http, dns)
    }

    /** [network]'s own DNS for [hostname] within [waitMs]; null when it gives no answer in time or fails. */
    fun lookupSystem(network: Network, hostname: String, waitMs: Long): List<InetAddress>? {
        val system = lookups.submit(Callable { network.getAllByName(hostname).toList() })
        return try {
            system.get(waitMs, TimeUnit.MILLISECONDS).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            system.cancel(true)
            null
        }
    }

    /**
     * The network's own DNS first, then the plain DNS [servers], all through [network]. One lookup takes at most
     * [budgetMs]; [close] (the check ended or was cancelled) stops every lookup still asking and closes its socket.
     */
    internal class FallbackDns(
        private val network: Network,
        private val servers: List<Pair<String, Int>>,
        private val systemWaitMs: Long,
        private val budgetMs: Long,
    ) : Dns {

        @Volatile
        private var closed = false
        private val sockets = mutableSetOf<DatagramSocket>()

        /** The record types to ask for, from the addresses the network has (both when it cannot be told). */
        private val families: IntArray by lazy {
            val addresses = SagerNet.connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
            if (addresses == null) {
                DnsMessage.families(hasIpv4 = true, hasGlobalIpv6 = true)
            } else {
                DnsMessage.families(
                    hasIpv4 = addresses.any { it is Inet4Address },
                    hasGlobalIpv6 = addresses.any { it is Inet6Address && DnsMessage.isGlobalIpv6(it.address) },
                )
            }
        }

        fun close() {
            closed = true
            synchronized(sockets) {
                sockets.forEach { it.close() }
                sockets.clear()
            }
        }

        override fun lookup(hostname: String): List<InetAddress> {
            val deadline = SystemClock.elapsedRealtime() + budgetMs
            val system = lookups.submit(Callable { network.getAllByName(hostname).toList() })
            try {
                val found = system.get(systemWaitMs, TimeUnit.MILLISECONDS)
                if (found.isNotEmpty()) return found
            } catch (e: Exception) {
                system.cancel(true)
                Logs.d("simple regime: the network's DNS gave no answer for $hostname: ${e.javaClass.simpleName}")
            }
            var gone: IOException? = null
            for (server in servers) {
                // The families the network can reach (an IPv6-only network gets its AAAA answers; IPv6 that is only
                // link- or site-local is no reason to try AAAA addresses, which would hang to the deadline).
                // A timed-out A question does not keep the AAAA one from being asked (DnsMessage.askFamilies).
                val found = DnsMessage.askFamilies(
                    families,
                    left = { if (closed) 0L else deadline - SystemClock.elapsedRealtime() },
                    ask = { type, left -> ask(server, hostname, type, left) },
                    failed = { e ->
                        if (ProbeFailures.isNetworkGone(e)) gone = e
                        Logs.d("simple regime: DNS ${server.first} gave no answer for $hostname: ${e.javaClass.simpleName}")
                    },
                )
                if (found.isNotEmpty()) return found
                if (closed || SystemClock.elapsedRealtime() >= deadline) break
            }
            // Carries the reason, so the request tells a network that went away from a name that is not found.
            throw UnknownHostException(hostname).apply { gone?.let { initCause(it) } }
        }

        private fun ask(server: Pair<String, Int>, hostname: String, type: Int, left: Long): List<InetAddress> {
            DatagramSocket().use { socket ->
                synchronized(sockets) {
                    if (closed) throw IOException("the check ended")
                    sockets += socket
                }
                try {
                    network.bindSocket(socket)
                    socket.soTimeout = left.coerceIn(1L, NetworkProber.FALLBACK_DNS_WAIT_MS.toLong()).toInt()
                    val id = Random.nextInt(0x10000)
                    val query = DnsMessage.query(id, hostname, type)
                    val target = InetSocketAddress(InetAddress.getByName(server.first), server.second)
                    socket.send(DatagramPacket(query, query.size, target))
                    val buffer = ByteArray(1500)
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    return DnsMessage.addresses(buffer, packet.length, id).map { InetAddress.getByAddress(hostname, it) }
                } finally {
                    synchronized(sockets) { sockets -= socket }
                }
            }
        }
    }
}
