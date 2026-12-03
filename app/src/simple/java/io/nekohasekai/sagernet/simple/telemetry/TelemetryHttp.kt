package io.nekohasekai.sagernet.simple.telemetry

import android.net.NetworkCapabilities
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.newHttpClient
import io.nekohasekai.sagernet.ktx.serviceConnected
import io.nekohasekai.sagernet.simple.regime.BoundNetwork
import okhttp3.ConnectionPool
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * One way a request reaches the backend (design D6, spec «Маршрут отправки»). [key]: the name in the log (`route=…`);
 * [wire]: the `route` the request itself carries (contract `BatchHeader.route`, `SyncRequest.route`): `core` through the
 * app's core, `direct` straight to the backend (the bound physical network and the default network alike).
 */
enum class TelemetryPath(@JvmField val key: String, @JvmField val wire: String) {
    /** Through the core: the mixed inbound (SOCKS on loopback), or the tun when the mixed inbound is off. */
    CORE("core", "core"),

    /** Past the VPN through the physical network's socket factory (`SagerNet.underlyingNetwork`). */
    DIRECT("direct", "direct"),

    /** The ordinary way over the default network (Crown's VPN not connected): straight to the backend too. */
    DEFAULT("default", "direct"),
}

/** Which paths an attempt tries, in order (pure: the JVM tests check every case). */
object TelemetryPaths {

    /**
     * [serviceConnected]: Crown's service runs connected (`serviceConnected()`); [foreignVpn]: another app's VPN is the
     * process's network ([isForeignVpn]); [physical]: a physical network is known. Crown connected: through the core,
     * then directly unless another VPN holds the device (its DNS fails only after ~10 s, issue #75). Not connected: the
     * default network only, never bound.
     */
    @JvmStatic
    fun plan(serviceConnected: Boolean, foreignVpn: Boolean, physical: Boolean): List<TelemetryPath> = when {
        !serviceConnected -> listOf(TelemetryPath.DEFAULT)
        physical && !foreignVpn -> listOf(TelemetryPath.CORE, TelemetryPath.DIRECT)
        else -> listOf(TelemetryPath.CORE)
    }

    /**
     * Another app's VPN: the process's active network is a VPN and it is not Crown's own (Crown's service is not
     * connected, or runs in proxy mode, which has no tun).
     */
    @JvmStatic
    fun isForeignVpn(activeIsVpn: Boolean, serviceConnected: Boolean, vpnMode: Boolean): Boolean =
        activeIsVpn && !(serviceConnected && vpnMode)
}

/**
 * The HTTP of the sender (design D6): timeouts 10 s to connect and 30 s a request (60 s the log package), no redirects,
 * HTTPS with the platform's trust (system CAs; a debug build also trusts user CAs through `debug-overrides` in
 * `network_security_config.xml`, for the stand). Never the app's "insecure" switch. Blocking: off the main thread.
 */
object TelemetryHttp {

    const val CONNECT_MS = 10_000L
    const val CALL_MS = 30_000L
    const val LOG_CALL_MS = 60_000L

    /** A route idle longer than this drops its idle connections before the next request ([Route.client]). */
    const val IDLE_MS = 2_000L

    private fun monotonicMs() = System.nanoTime() / 1_000_000

    private const val USER_AGENT = "Crown-Telemetry"
    private val JSON = "application/json".toMediaType()

    private val base: OkHttpClient by lazy { configure(OkHttpClient.Builder()).build() }

    private fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .connectTimeout(CONNECT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(CALL_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(CALL_MS, TimeUnit.MILLISECONDS)
        .callTimeout(CALL_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)

    /**
     * A route opened for one attempt; [close] it at the end. Its client has a connection pool of its own, emptied on
     * [close] ([forAttempt]; DIRECT: BoundNetwork's client).
     */
    class Route internal constructor(
        @JvmField val path: TelemetryPath,
        @JvmField val http: OkHttpClient,
        private val onClose: () -> Unit = {},
    ) : Closeable {
        @Volatile
        private var lastEnd = 0L

        /**
         * [http] for the next request. A one-shot body cannot be re-sent when a pooled connection turns out dead, and
         * OkHttp probes an idle one only after 10 s, so after a pause inside the attempt (the `/v1/sync` step applying
         * a remote change: a log bundle built, a reconnect) longer than [IDLE_MS] the idle connections of this route's
         * own pool are dropped first: the server may have closed them by its keep-alive (stand 5 s, backend ~10 s).
         */
        internal fun client(nowMs: Long = monotonicMs()): OkHttpClient {
            val last = lastEnd
            if (last != 0L && nowMs - last > IDLE_MS) http.connectionPool.evictAll()
            return http
        }

        /** A request on this route ended (answered or failed). */
        internal fun ended(nowMs: Long = monotonicMs()) {
            lastEnd = nowMs
        }

        override fun close() = try {
            onClose()
        } catch (e: Throwable) {
            Unit
        }
    }

    /** The paths for this moment ([TelemetryPaths.plan]) as the device sees them. */
    @JvmStatic
    fun plan(): List<TelemetryPath> {
        val connected = serviceConnected()
        val active = try {
            SagerNet.connectivity.activeNetwork?.let { SagerNet.connectivity.getNetworkCapabilities(it) }
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (e: Throwable) {
            // Unreadable: taken for a VPN, so no bound attempt can go around another app's VPN.
            true
        }
        val vpnMode = DataStore.serviceMode == Key.MODE_VPN
        return TelemetryPaths.plan(
            serviceConnected = connected,
            foreignVpn = TelemetryPaths.isForeignVpn(active, connected, vpnMode),
            physical = SagerNet.underlyingNetwork != null,
        )
    }

    /**
     * A client for [path]; null when that path does not exist now. DIRECT is planned again here: the plan was read
     * before the core's request, and another app's VPN may have taken over meanwhile (no bound socket around it).
     */
    @JvmStatic
    fun open(path: TelemetryPath): Route? = when (path) {
        // The app's own "through the proxy" client: SOCKS on the mixed inbound (its auth included) while the service
        // runs, the tun without the mixed inbound (failing rather than going around it). Not net_insecure.
        TelemetryPath.CORE -> forAttempt(path, configure(newHttpClient(viaProxy = true, allowInsecure = false).newBuilder()).build())
        // BoundNetwork's client already has a pool of its own, emptied by its close.
        TelemetryPath.DIRECT -> SagerNet.underlyingNetwork?.takeIf { TelemetryPath.DIRECT in plan() }?.let { network ->
            // The network's own DNS only, within the connect timeout (no fallback servers: no SimpleConfig here).
            val client = BoundNetwork.client(network, base, systemDnsWaitMs = CONNECT_MS, lookupBudgetMs = CONNECT_MS)
            Route(path, client.http, client::close)
        }
        TelemetryPath.DEFAULT -> forAttempt(path, base)
    }

    /**
     * A route on [client] with a connection pool of this attempt only, emptied when the route closes. The body is
     * one-shot ([OneShotBody]), so OkHttp cannot re-send it on a fresh connection when a pooled one turns out dead, and
     * it probes an idle connection only after 10 s idle: a connection kept from the previous attempt that the server
     * or a proxy closed meanwhile (keep-alive 5-10 s) would fail the next attempt at once on a healthy server. Inside
     * one attempt the requests follow each other at once and share the connection.
     */
    @JvmStatic
    internal fun forAttempt(path: TelemetryPath, client: OkHttpClient): Route {
        val http = client.newBuilder().connectionPool(ConnectionPool()).build()
        return Route(path, http) { http.connectionPool.evictAll() }
    }

    /**
     * POSTs [body] (JSON; gzipped here when [gzip], or already gzipped when [gzipped]) to `backend + path` over
     * [route]; the answer's body is read up to [maxBody] bytes. Throws IOException when no whole HTTP answer came
     * (connection, DNS, TLS, timeout, a reset while the answer's body is read): the caller treats it as a 503 without
     * `Retry-After` (TelemetryProtocol.eventsReaction(null)). C8: [contentType] (JSON when null) and extra [headers]
     * for the log bundle (`application/zip`, `Crown-Identity`, `Crown-Log-Id`).
     */
    @JvmStatic
    fun post(
        route: Route,
        path: String,
        body: ByteArray,
        gzip: Boolean,
        maxBody: Int,
        callMs: Long = CALL_MS,
        gzipped: Boolean = false,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): TelemetryProtocol.Answer {
        val payload = if (gzip && !gzipped) gzip(body) else body
        val http = route.client()
        val client = if (callMs == CALL_MS) http else http.newBuilder()
            .callTimeout(callMs, TimeUnit.MILLISECONDS).readTimeout(callMs, TimeUnit.MILLISECONDS)
            .writeTimeout(callMs, TimeUnit.MILLISECONDS).build()
        try {
            return execute(client, Telemetry.backendUrl() + path, payload, gzip || gzipped, maxBody, contentType, headers)
        } finally {
            route.ended()
        }
    }

    /**
     * One POST of [payload] to [url] over [client] (the part of [post] the JVM tests run against a local server).
     * [contentType] (JSON when null) and [headers]: C8's log bundle.
     */
    @JvmStatic
    internal fun execute(
        client: OkHttpClient,
        url: String,
        payload: ByteArray,
        gzipped: Boolean,
        maxBody: Int,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): TelemetryProtocol.Answer {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .apply { if (gzipped) header("Content-Encoding", "gzip") }
            .apply { for ((name, value) in headers) header(name, value) }
            .post(OneShotBody(payload, contentType?.toMediaType() ?: JSON))
            .build()
        client.newCall(request).execute().use { response ->
            val text = readCapped(response.body.byteStream(), maxBody)
            return TelemetryProtocol.Answer(response.code, text, response.header("Retry-After"))
        }
    }

    /**
     * A body OkHttp sends at most once per call ([isOneShot]): no re-send once it began to go out (a reset is "no
     * answer", TelemetryProtocol.eventsReaction(null), repeated after a pause) and no follow-up re-POST on a 408, 421
     * or 503 with `Retry-After: 0`. The name's addresses are still tried one after another on a connect failure (the
     * exchange finder does that, whatever retryOnConnectionFailure says). Keep [isOneShot]: retryOnConnectionFailure
     * alone would not stop those re-POSTs.
     */
    private class OneShotBody(private val bytes: ByteArray, private val type: MediaType = JSON) : RequestBody() {
        override fun contentType() = type
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    @JvmStatic
    fun gzip(bytes: ByteArray): ByteArray = TelemetryProtocol.gzip(bytes)

    /** Up to [max] bytes as UTF-8; a longer body is cut (then it no longer parses, which is what a cut body deserves). */
    private fun readCapped(input: java.io.InputStream, max: Int): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (buffer.size() < max) {
            val n = input.read(chunk, 0, minOf(chunk.size, max - buffer.size()))
            if (n < 0) break
            buffer.write(chunk, 0, n)
        }
        return buffer.toString("UTF-8")
    }

    /** No network at all now (a failed attempt then says "no network"). */
    @JvmStatic
    fun noNetwork(): Boolean = TelemetryNet.read().type == NetContext.NONE

    /** A short, address-free name of a failure for the log. */
    @JvmStatic
    fun describe(e: Throwable): String = e.javaClass.simpleName
}
