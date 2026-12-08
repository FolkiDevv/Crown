package io.nekohasekai.sagernet.simple.servers

import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.simple.SimpleUi

/**
 * Which stored URL test results the simple interface shows (simple-ui "Фоновая проверка серверов"): one measured less
 * than [MAX_AGE_S] ago in the physical network the device is in now. An older one, or one of another network, says
 * nothing about the server now: it is shown as not tested until a check measures it again. Pure, for JVM unit tests.
 */
object LatencyFreshness {

    /** A result older than this is not shown. */
    const val MAX_AGE_S = 10 * 60L

    /** The earliest `latency_at` (epoch seconds) still shown at [now], in a network seen since [networkSince]. */
    fun cutoff(now: Long, networkSince: Long): Long = maxOf(now - MAX_AGE_S, networkSince)

    /**
     * [latency] as shown: 0 (not tested) when it was measured before [cutoff], or never, or while the local network was
     * down ([ProxyEntity.LATENCY_INCONCLUSIVE], stored since upstream 2.1.1): that says nothing about the server.
     */
    fun shown(latency: Int, testedAt: Long, cutoff: Long): Int =
        if (testedAt > 0L && testedAt >= cutoff && latency != ProxyEntity.LATENCY_INCONCLUSIVE) latency else 0
}

/** The physical network the UI process saw last ([handle], `Network.getNetworkHandle`) and since when (epoch seconds). */
data class NetworkMark(val handle: Long, val since: Long) {

    fun encode(): String = "$handle@$since"

    companion object {
        /** null for anything unreadable. */
        fun decode(text: String?): NetworkMark? {
            val handle = text?.substringBefore('@', "")?.toLongOrNull() ?: return null
            val since = text.substringAfter('@', "").toLongOrNull()?.takeIf { it >= 0L } ?: return null
            return NetworkMark(handle, since)
        }

        /**
         * The mark at [now] with [current] the network now (null: none, or not known yet): [stored] while it is the
         * same network or none is known, else a new mark from [now]. Android gives every connection a new handle, so a
         * reconnection to the same Wi-Fi counts as another network too. A mark from the future (the clock went back)
         * starts again at [now]: otherwise every new result would read as measured before it.
         */
        fun next(stored: NetworkMark?, current: Long?, now: Long): NetworkMark? = when {
            stored != null && stored.since > now -> NetworkMark(current ?: stored.handle, now)
            current == null -> stored
            stored?.handle == current -> stored
            else -> NetworkMark(current, now)
        }
    }
}

/**
 * Since when the device has been in the physical network it is in now, as the UI process saw it
 * (`SagerNet.underlyingNetwork`, never the VPN network), kept in SharedPreferences `simple_ui` so that a new process
 * knows whether the network changed while it was gone. Only the UI process reads and writes it.
 */
object LatencyNetwork {

    private const val KEY = "servers_latency_network"
    private val lock = Any()

    /** Epoch seconds; 0 while no network was ever seen. Any thread. */
    fun since(context: Context, now: Long): Long = synchronized(lock) {
        val prefs = context.getSharedPreferences(SimpleUi.PREFS, Context.MODE_PRIVATE)
        val stored = NetworkMark.decode(prefs.getString(KEY, null))
        val next = NetworkMark.next(stored, physicalNetwork()?.networkHandle, now)
        if (next != null && next != stored) prefs.edit().putString(KEY, next.encode()).apply()
        next?.since ?: 0L
    }

    /**
     * The listener's network, else (a new process before its first callback) the active network when it is not a VPN,
     * as «Починка» finds it.
     */
    private fun physicalNetwork(): Network? {
        SagerNet.underlyingNetwork?.let { return it }
        val active = SagerNet.connectivity.activeNetwork ?: return null
        val caps = SagerNet.connectivity.getNetworkCapabilities(active) ?: return null
        return active.takeIf { !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
    }

    /** [LatencyFreshness.cutoff] now. */
    fun cutoff(context: Context): Long {
        val now = System.currentTimeMillis() / 1000
        return LatencyFreshness.cutoff(now, since(context, now))
    }
}
