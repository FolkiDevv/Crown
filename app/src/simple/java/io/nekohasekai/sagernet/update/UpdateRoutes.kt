package io.nekohasekai.sagernet.update

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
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
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.simple.guard.OwnerGuard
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
        // The exact values validated against the running core must also be used for CONNECT.
        val auth = DataStore.inboundAuth
        val mixed = Mixed(
            DataStore.inboundAddress.ifBlank { LOCALHOST }, DataStore.inboundSocksPort,
            if (auth) DataStore.inboundUser else null, if (auth) DataStore.inboundPass else null,
        )
        val path = if (app.isBgProcess) {
            choose(previous, failure, status, vpn != null, physical != null, mixed)
        } else {
            withTimeoutOrNull(10_000) {
                CoreServiceClient.call {
                    it.nextUpdateRoute(
                        previous, failure, status, vpn != null, physical != null,
                        mixed.address, mixed.port, mixed.username, mixed.password,
                    )
                }
            }.orEmpty()
        }
        Logs.d("Updater route: ${path.ifEmpty { "none" }} (previous=$previous failure=$failure status=$status)")
        val builder = updateClient(timeoutSeconds)
        when (path) {
            "mixed" -> builder.mixed(mixed)
            "system" -> Unit // No socket binding, DNS override or proxy override on API 24–28.
            "vpn" -> builder.bind(vpn ?: return@UpdateTransport null)
            "direct" -> builder.bind(physical ?: return@UpdateTransport null)
            else -> return@UpdateTransport null
        }
        UpdateTransport.Attempt(if (path == "direct" || path == "system") "direct" else "tunnel", builder.build())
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
    fun choose(
        previous: String, failure: String, status: Int, vpn: Boolean, physical: Boolean, mixed: Mixed,
    ): String {
        val state = DataStore.serviceState
        val service = DataStore.baseService
        val connected = state.connected && service != null
        val ownVpn = connected && service is VpnService
        val tunnel = if (connected) {
            val proxy = service.data.proxy?.takeIf { it.isInitialized() } ?: return ""
            liveTunnel(JSONObject(proxy.config.coreConfig), mixed, ownVpn && vpn) ?: return ""
        } else ""
        val stopped = service == null && (state == BaseService.State.Idle || state == BaseService.State.Stopped)
        val proxyOnly = DataStore.netUseProxy
        val system = useSystem(Build.VERSION.SDK_INT, stopped, previous.isNotEmpty(), proxyOnly, vpn, physical)
        val direct = (previous.isNotEmpty() || tunnel.isEmpty()) && directAllowed(
            physical, vpn, ownVpn, connected, stopped, previous.isNotEmpty(),
            proxyOnly, DataStore.allowBypass && (service as? VpnService)?.bypassEnabled == true,
            AlwaysOnVpn.state(),
        ) && (!connected || permitsBypass(service))
        return when (Mobile.nextUpdateRoute(previous, failure, status, tunnel.isNotEmpty(), direct || system, false)) {
            "tunnel" -> tunnel
            "direct" -> when {
                system -> "system"
                direct -> "direct"
                else -> ""
            }
            else -> ""
        }
    }

    // Before Android 10 a stopped app can use the OS default, but cannot prove bypass is allowed.
    internal fun useSystem(
        sdk: Int, stopped: Boolean, retry: Boolean, proxyOnly: Boolean, vpn: Boolean, physical: Boolean,
    ) = sdk < 29 && stopped && !retry && !proxyOnly && !vpn && physical

    internal class Mixed(val address: String, val port: Int, val username: String?, val password: String?) {
        val host = when (address) {
            "::1" -> "::1"
            "::", "0.0.0.0", "localhost", LOCALHOST -> LOCALHOST
            else -> null
        }

        fun matches(inbound: JSONObject): Boolean {
            if (host == null || inbound.optString("type") != "mixed" || inbound.optString("listen") != address ||
                inbound.optInt("listen_port") != port || port !in 1..65535
            ) return false
            if (username == null) return password == null && !inbound.has("users")
            val users = inbound.optJSONArray("users") ?: return false
            if (users.length() != 1) return false
            val user = users.getJSONObject(0)
            return user.getString("username") == username && user.getString("password") == password
        }
    }

    // null means the live listener and settings disagree. Do not send credentials or fall back.
    internal fun liveTunnel(config: JSONObject, mixed: Mixed, vpn: Boolean): String? {
        val inbounds = config.optJSONArray("inbounds") ?: return null
        for (i in 0 until inbounds.length()) {
            val inbound = inbounds.getJSONObject(i)
            if (inbound.optString("tag") == Tags.MIXED_IN) {
                return if (mixed.matches(inbound)) "mixed" else null
            }
        }
        return if (vpn) "vpn" else ""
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
        val active = RouteManager.get(proxy.routeId) ?: return false
        val pending = RouteManager.routeFor(proxy.profile.groupId)
        return permitsProfiles(active, pending) && permitsRules(proxy.config.coreConfig)
    }

    internal fun permitsProfiles(active: RouteProfile, pending: RouteProfile): Boolean =
        listOf(active, pending).all { profile ->
            profile.default_outbound_id != OutboundIds.BLOCK &&
                profile.rules.none { !it.disabled && it.effectiveAction() == "reject" }
        }

    internal fun permitsRules(config: String): Boolean {
        val rules = JSONObject(config).getJSONObject("route").getJSONArray("rules")
        // Neither the DNS guard nor these are about this app's own requests.
        val outsideApps = listOf(OwnerGuard.rule(), OwnerGuard.pingRule()).map { JSONObject(it.toString()).toString() }
        return (0 until rules.length()).none {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "reject" && rule.optString("inbound") != Tags.DNS_IN && rule.toString() !in outsideApps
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
    private fun OkHttpClient.Builder.mixed(mixed: Mixed) {
        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(checkNotNull(mixed.host), mixed.port)))
        if (mixed.username != null) {
            val credential = Credentials.basic(mixed.username, checkNotNull(mixed.password))
            proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder().header("Proxy-Authorization", credential).build()
            }
        }
    }
}
