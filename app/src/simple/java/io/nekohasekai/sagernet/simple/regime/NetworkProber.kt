package io.nekohasekai.sagernet.simple.regime

import android.net.Network
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.simple.config.SimpleConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * The requests of a network check (design.md D6): HTTPS `HEAD` to every configured address, all at once, through the
 * given physical [Network] (its socket factory), so the VPN does not carry them. Only the fixed address, a neutral
 * User-Agent and the standard headers go out: no cookies, no cache, no identifiers (traffic-modes "Приватность
 * проверок"). Any HTTP answer means reachable; redirects are not followed, so nothing but the configured address is
 * asked.
 *
 * Names are looked up with the network's own DNS; when that gives no answer quickly, with the whitelisted DNS servers
 * of the configuration (`whitelistDns`, plain ones only) over the same network, so a network whose own DNS is broken
 * is not taken for one without internet. A whitelisted network that also filters DNS answers is still told apart: the
 * blocked addresses then fail at their connection instead of at the lookup.
 *
 * «Починка» (batch 7) checks the same way in the UI process, and makes its other requests over the physical network
 * with [client], [askPlain] and [lookupSystem].
 */
object NetworkProber {

    /** Connect and read timeout of one request (design.md D6). */
    const val TIMEOUT_MS = 4_000L

    /** How long the network's own DNS may take before the whitelisted servers are asked. */
    const val SYSTEM_DNS_WAIT_MS = 1_500L

    /** One fallback DNS question waits this long for its answer. */
    const val FALLBACK_DNS_WAIT_MS = 1_500

    /** One request, the name lookup included, ends after this at the latest. */
    const val DEADLINE_MS = 8_000L

    /** Not OkHttp's default, which names the library and its version. */
    private const val USER_AGENT = "Mozilla/5.0"

    private val baseClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            // Lets a request go on to the next address of a name when one refuses; each request still ends at
            // [DEADLINE_MS] (its call is cancelled then), and redirects stay off.
            .retryOnConnectionFailure(true)
            .build()
    }

    /** The name lookup of one request takes at most this, so the connection keeps time within [DEADLINE_MS]. */
    const val LOOKUP_BUDGET_MS = 4_000L

    /** At most this many plain `whitelistDns` servers are asked by one lookup. */
    const val MAX_FALLBACK_SERVERS = 4

    data class Result(
        val allowed: List<ProbeOutcome>,
        val blocked: List<ProbeOutcome>,
        val elapsedMs: Long,
        /** The network was gone by the end of the check (Android no longer has its link). */
        val linkLost: Boolean = false,
    ) {
        val regime: Regime get() = RegimeClassifier.classify(allowed, blocked)

        /** The network went away during the check: the answers are partial and prove nothing. */
        val inconclusive: Boolean get() = linkLost || RegimeClassifier.inconclusive(allowed, blocked)

        /** Whitelists found while some allowed address did not answer either: worth a second look before applying. */
        val partial: Boolean get() = regime == Regime.WHITELIST && allowed.any { !it.reachable }

        fun summary(): String {
            val skipped = (allowed + blocked).count { it == ProbeOutcome.SKIPPED }
            val counts = "allowed ${allowed.count { it.reachable }}/${allowed.size}, " +
                "blocked ${blocked.count { it.reachable }}/${blocked.size} reachable" +
                if (skipped > 0) ", $skipped not awaited" else ""
            val gone = (allowed + blocked).count { it == ProbeOutcome.NETWORK_GONE }
            return when {
                gone > 0 -> "$counts, $gone failed as the network went away"
                linkLost -> "$counts, the network was gone at the end"
                else -> counts
            }
        }
    }

    /**
     * Checks [network] with the addresses of [config]; cancelling it aborts the requests. With [stopAtNormal] (the
     * watcher) the first blocked address that answers ends the check as [Regime.NORMAL] and the other requests are
     * not awaited ([ProbeRound]); without it (the «Починка», which counts the answers) every request is awaited.
     */
    suspend fun probe(network: Network, config: SimpleConfig, stopAtNormal: Boolean = false): Result {
        val client = client(network, config)
        val start = System.nanoTime()
        try {
            val (allowed, blocked) = ProbeRound.run(config.probesAllowed, config.probesBlocked, stopAtNormal) {
                request(client.http, it)
            }
            return Result(
                allowed,
                blocked,
                (System.nanoTime() - start) / 1_000_000,
                linkLost = SagerNet.connectivity.getLinkProperties(network) == null,
            )
        } finally {
            client.close()
        }
    }

    /** A client of one check or of one request of «Починка», bound to [network]; [close][BoundNetwork.NetworkClient.close] it. */
    fun client(network: Network, config: SimpleConfig): BoundNetwork.NetworkClient = BoundNetwork.client(
        network,
        baseClient,
        servers = config.whitelistDns.mapNotNull { DnsMessage.plainServer(it) }.take(MAX_FALLBACK_SERVERS),
    )

    /** A request without cookies or identifiers ("Приватность проверок"): [address] with the neutral User-Agent. */
    fun head(address: String): Request = Request.Builder().url(address).head().header("User-Agent", USER_AGENT).build()

    private suspend fun request(client: OkHttpClient, address: String): ProbeOutcome =
        withTimeoutOrNull(DEADLINE_MS) {
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(head(address))
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                        if (continuation.isActive) continuation.resume(ProbeOutcome.REACHABLE)
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        val outcome = when {
                            ProbeFailures.isNetworkGone(e) -> ProbeOutcome.NETWORK_GONE
                            e is SocketTimeoutException -> ProbeOutcome.TIMEOUT
                            else -> ProbeOutcome.UNREACHABLE
                        }
                        if (continuation.isActive) continuation.resume(outcome)
                    }
                })
            }
        } ?: ProbeOutcome.TIMEOUT

    /**
     * One plain DNS question to [server] (host, port) through [network]: [hostname]'s records of [type]. Throws when
     * no answer comes within [waitMs]; empty for an error answer. «Починка» asks the direct DNS server with it.
     */
    fun askPlain(
        network: Network,
        server: Pair<String, Int>,
        hostname: String,
        type: Int,
        waitMs: Int = FALLBACK_DNS_WAIT_MS,
    ): List<InetAddress> {
        DatagramSocket().use { socket ->
            network.bindSocket(socket)
            socket.soTimeout = waitMs
            val id = Random.nextInt(0x10000)
            val query = DnsMessage.query(id, hostname, type)
            val target = InetSocketAddress(InetAddress.getByName(server.first), server.second)
            socket.send(DatagramPacket(query, query.size, target))
            val buffer = ByteArray(1500)
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet)
            return DnsMessage.addresses(buffer, packet.length, id).map { InetAddress.getByAddress(hostname, it) }
        }
    }

    /** [network]'s own DNS for [hostname] within [waitMs]; null when it gives no answer in time or fails. */
    fun lookupSystem(network: Network, hostname: String, waitMs: Long): List<InetAddress>? =
        BoundNetwork.lookupSystem(network, hostname, waitMs)
}
