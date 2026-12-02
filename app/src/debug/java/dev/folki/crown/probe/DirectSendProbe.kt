package dev.folki.crown.probe

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Process
import android.util.Log
import io.nekohasekai.sagernet.SagerNet
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Throwaway research probe (FolkiDevv/Crown#75), debug builds only.
 *
 * `adb shell am broadcast -n dev.folki.crown.debug/dev.folki.crown.probe.DirectSendProbe\$Main -a dev.folki.crown.probe.RUN --es url https://10.0.2.2:18143/x --es tag <label>`
 * (or `\$Bg` for the :bg process) makes, from that process:
 *  - `bound`: an HTTPS GET through the physical network's socketFactory + dns (the way NetworkProber does it),
 *  - `default`: the same GET with a plain client (whatever route the app's uid has: tun or not),
 *  - `rawbind`: Network.bindSocket on a fresh socket, then a TCP connect, to see EPERM where it happens.
 * Each result goes to logcat (tag CrownProbe) and to files/probe.log.
 */
open class DirectSendProbe(private val proc: String) : BroadcastReceiver() {

    class Main : DirectSendProbe("main")
    class Bg : DirectSendProbe("bg")

    override fun onReceive(context: Context, intent: Intent) {
        val url = intent.getStringExtra("url") ?: return
        val tag = intent.getStringExtra("tag") ?: "-"
        val pending = goAsync()
        Thread {
            try {
                run(context.applicationContext, url, tag)
            } catch (e: Throwable) {
                log(context, "$tag $proc FATAL ${chain(e)}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun run(context: Context, url: String, tag: String) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        val activeVpn = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        @Suppress("DEPRECATION")
        val all = cm.allNetworks.joinToString(",") { n ->
            val c = cm.getNetworkCapabilities(n)
            val kind = when {
                c == null -> "?"
                c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                else -> "other"
            }
            "$n:$kind"
        }
        @Suppress("DEPRECATION")
        val firstPhysical = cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        }
        val underlying = SagerNet.underlyingNetwork
        val physical = underlying ?: firstPhysical
        log(
            context,
            "$tag $proc ctx uid=${Process.myUid()} pid=${Process.myPid()} active=$active vpnDefault=$activeVpn " +
                "all=[$all] underlying=$underlying firstPhysical=$firstPhysical",
        )

        if (physical == null) {
            log(context, "$tag $proc bound SKIP no physical network")
        } else {
            log(context, "$tag $proc rawbind ${rawBind(physical, url)}")
            log(context, "$tag $proc bound(net=$physical) ${get(client(physical), "$url?k=bound-$proc-$tag")}")
        }
        log(context, "$tag $proc default ${get(client(null), "$url?k=default-$proc-$tag")}")
    }

    private fun rawBind(network: Network, url: String): String {
        val u = url.toHttpUrlCompat()
        val socket = java.net.Socket()
        return try {
            network.bindSocket(socket)
            try {
                socket.connect(InetSocketAddress(u.first, u.second), 5000)
                "OK bind+connect"
            } catch (e: Throwable) {
                "bind OK, connect FAIL ${chain(e)}"
            }
        } catch (e: Throwable) {
            "bind FAIL ${chain(e)}"
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun String.toHttpUrlCompat(): Pair<String, Int> {
        val u = java.net.URI(this)
        return u.host to (if (u.port > 0) u.port else 443)
    }

    private fun get(client: OkHttpClient, url: String): String {
        val started = System.nanoTime()
        return try {
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val body = r.body.string().take(80).replace('\n', ' ')
                "OK ${r.code} ${ms(started)}ms body=$body"
            }
        } catch (e: Throwable) {
            "FAIL ${ms(started)}ms ${chain(e)}"
        }
    }

    private fun ms(started: Long) = (System.nanoTime() - started) / 1_000_000

    private fun client(network: Network?): OkHttpClient {
        val b = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .sslSocketFactory(trustAll.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
        if (network != null) {
            b.socketFactory(network.socketFactory)
            b.dns { host -> network.getAllByName(host).toList() }
        }
        return b.build()
    }

    companion object {
        private const val TAG = "CrownProbe"

        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        private val trustAll: SSLContext =
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), SecureRandom()) }

        fun chain(e: Throwable): String {
            val parts = mutableListOf<String>()
            var t: Throwable? = e
            while (t != null && parts.size < 5) {
                parts += "${t.javaClass.simpleName}: ${t.message}"
                t = t.cause
            }
            return parts.joinToString(" <- ")
        }

        @Synchronized
        fun log(context: Context, line: String) {
            Log.i(TAG, line)
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            runCatching { File(context.filesDir, "probe.log").appendText("$ts $line\n") }
        }
    }
}
