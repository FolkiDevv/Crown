package io.nekohasekai.sagernet.update

import android.net.Network
import android.net.NetworkCapabilities
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.CoreServiceClient
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.ktx.LOCALHOST
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.utils.AlwaysOnVpn
import io.throneproj.mobile.Mobile
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal object UpdateRoutes {
    fun transport(timeoutSeconds: Long = 30) = UpdateTransport { previous, failure, status ->
        val cm = SagerNet.connectivity
        val active = cm.activeNetwork
        val vpn = active?.takeIf { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        val physical = (if (vpn != null) SagerNet.underlyingNetwork else active)?.takeIf {
            val caps = cm.getNetworkCapabilities(it) ?: return@takeIf false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val path = if (app.isBgProcess) {
            choose(previous, failure, status, vpn != null, physical != null)
        } else {
            withTimeoutOrNull(10_000) {
                CoreServiceClient.call { it.nextUpdateRoute(previous, failure, status, vpn != null, physical != null) }
            }.orEmpty()
        }
        Logs.d("Updater route: ${path.ifEmpty { "none" }} (previous=$previous failure=$failure status=$status)")
        val builder = updateClient(timeoutSeconds)
        when (path) {
            "mixed" -> builder.mixed()
            "vpn" -> builder.bind(vpn ?: return@UpdateTransport null)
            "direct" -> builder.bind(physical ?: return@UpdateTransport null)
            else -> return@UpdateTransport null
        }
        UpdateTransport.Attempt(if (path == "direct") "direct" else "tunnel", builder.build())
    }

    internal fun updateClient(timeoutSeconds: Long) = OkHttpClient.Builder()
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followSslRedirects(false)
        // OkHttp otherwise repeats a 503 with Retry-After: 0 on the same route.
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }

    /** Called only in :bg. Read the actual service even when no activity is bound. */
    fun choose(previous: String, failure: String, status: Int, vpn: Boolean, physical: Boolean): String {
        val state = DataStore.serviceState
        val service = DataStore.baseService
        val connected = state.connected && service != null
        val ownVpn = connected && service is VpnService
        val tunnel = when {
            !connected -> ""
            !DataStore.mixedInboundDisabled -> "mixed"
            ownVpn && vpn -> "vpn"
            else -> ""
        }
        val stopped = service == null && (state == BaseService.State.Idle || state == BaseService.State.Stopped)
        val direct = (previous.isNotEmpty() || tunnel.isEmpty()) && directAllowed(
            physical, vpn, ownVpn, connected, stopped, previous.isNotEmpty(),
            DataStore.netUseProxy, DataStore.allowBypass && (service as? VpnService)?.bypassEnabled == true,
            AlwaysOnVpn.state(),
        ) && (!connected || service != null && permitsBypass(service))
        return when (Mobile.nextUpdateRoute(previous, failure, status, tunnel.isNotEmpty(), direct, false)) {
            "tunnel" -> tunnel
            "direct" -> if (direct) "direct" else ""
            else -> ""
        }
    }

    internal fun directAllowed(
        physical: Boolean,
        vpn: Boolean,
        ownVpn: Boolean,
        connected: Boolean,
        stopped: Boolean,
        retry: Boolean,
        proxyOnly: Boolean,
        allowBypass: Boolean,
        alwaysOn: AlwaysOnVpn.State,
    ): Boolean = physical && (!vpn || ownVpn) && (connected || !retry && stopped) &&
        !proxyOnly && (!ownVpn || allowBypass) &&
        (alwaysOn == AlwaysOnVpn.State.OFF || alwaysOn == AlwaysOnVpn.State.ON)

    // Check both the running config and edits awaiting a restart. A custom config or a block rule
    // can't safely be second-guessed here. The generated DNS-only guard never matches an HTTPS update.
    private fun permitsBypass(service: BaseService.Interface): Boolean {
        val proxy = service.data.proxy ?: return false
        if (!proxy.isInitialized() || proxy.routeId <= 0) return false
        val profile = RouteManager.get(proxy.routeId) ?: return false
        if (profile.default_outbound_id == OutboundIds.BLOCK || profile.rules.any { it.effectiveAction() == "reject" }) {
            return false
        }
        return permitsRules(proxy.config.coreConfig)
    }

    internal fun permitsRules(config: String): Boolean {
        val rules = JSONObject(config).getJSONObject("route").getJSONArray("rules")
        return (0 until rules.length()).none {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "reject" && rule.optString("inbound") != Tags.DNS_IN
        }
    }

    private fun OkHttpClient.Builder.bind(network: Network) {
        proxy(Proxy.NO_PROXY)
        socketFactory(network.socketFactory)
        dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
        })
    }

    // HTTPS CONNECT sends the target hostname to the mixed inbound, including after a redirect.
    private fun OkHttpClient.Builder.mixed() {
        val host = when (DataStore.inboundAddress) {
            "::1" -> "::1"
            else -> LOCALHOST
        }
        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, DataStore.inboundSocksPort)))
        if (DataStore.inboundAuth) {
            val credential = Credentials.basic(DataStore.inboundUser, DataStore.inboundPass)
            proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder().header("Proxy-Authorization", credential).build()
            }
        }
    }
}
