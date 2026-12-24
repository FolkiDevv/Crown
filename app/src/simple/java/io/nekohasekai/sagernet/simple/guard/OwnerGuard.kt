package io.nekohasekai.sagernet.simple.guard

import android.os.Build
import android.os.Process
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf

/**
 * Keeps the apps outside the VPN out of its tunnel (touch point 44). Android routes them around it, but an app may
 * still send from the tunnel's interface by itself (SO_BINDTODEVICE and IP_PKTINFO need no permission), and the answer
 * tells it the exit address. Android names the owner of a connection only when the owner is in the VPN
 * (getConnectionOwnerUid), so the core refuses what comes out of the tunnel without a named owner.
 */
object OwnerGuard {

    /** What the route tester says about a connection from no particular app: one that is in the VPN. */
    const val SOME_APP = "app"

    /** The build of Android that was seen naming the apps behind plain DNS queries. */
    const val KEY_NAMES_DNS_OWNERS = "simple_names_dns_owners"

    private const val TCP = 6
    private const val DNS_PORT = 53
    private const val DNS_OVER_TLS_PORT = 853

    /**
     * Whether some app may be outside the VPN: a per-app list is set or the user has another profile (a work one),
     * whose apps the VPN does not cover. Before Android 10 owners come from procfs, which names every app.
     */
    @JvmStatic
    fun isNeeded(perAppList: Boolean, profiles: Int, sdk: Int = Build.VERSION.SDK_INT): Boolean =
        sdk >= Build.VERSION_CODES.Q && (perAppList || profiles > 1)

    /** The route and the DNS rule. */
    @JvmStatic
    fun rule(): JsonObject = jsonObjectOf(
        "type" to "logical",
        "mode" to "and",
        "rules" to JsonArray.of(
            jsonObjectOf("inbound" to Tags.TUN_IN, "network" to JsonArray.of("tcp", "udp")),
            jsonObjectOf("package_name_regex" to ".", "invert" to true),
        ),
        "action" to "reject",
    )

    /**
     * Pings have no owner to ask for. A WireGuard server forwards them, which shows the pinged host the exit address, so
     * the tunnel answers them itself, as the core does for servers that cannot forward them.
     */
    @JvmStatic
    fun pingRule(): JsonObject =
        jsonObjectOf("inbound" to Tags.TUN_IN, "network" to "icmp", "action" to "reject", "method" to "reply")

    /** A name for the owner [uid] whatever Android knows of it, so that only an unnamed one is refused. */
    @JvmStatic
    fun names(uid: Int, packages: List<String>): List<String> = packages.ifEmpty { listOf("uid:$uid") }

    fun systemDns(servers: Collection<String>, privateDnsHost: () -> Boolean) = SystemDns(
        servers,
        appsNamed = DataStore.configurationStore.getString(KEY_NAMES_DNS_OWNERS) == Build.FINGERPRINT,
        onAppsNamed = { DataStore.configurationStore.putString(KEY_NAMES_DNS_OWNERS, Build.FINGERPRINT) },
        privateDnsHost = privateDnsHost,
    )

    /**
     * The system's DNS in a VPN that takes only chosen apps. netd is outside such a VPN, yet with Private DNS set to a
     * host name it sends those apps' queries from its own sockets (DNS over TLS, and the look-up of that host), and
     * some Androids do so with every query. [servers] are the tunnel's DNS addresses.
     *
     * An app outside the VPN looks the same as netd, so what passes here passes for it too. Refusing it would leave the
     * apps in the VPN without DNS, and Android does not tell which addresses its Private DNS host has.
     */
    class SystemDns(
        private val servers: Collection<String>,
        /** An app was seen as the owner of a plain query, so this Android names them. */
        @Volatile private var appsNamed: Boolean,
        private val onAppsNamed: () -> Unit,
        private val privateDnsHost: () -> Boolean,
        private val sdk: Int = Build.VERSION.SDK_INT,
    ) {

        private fun isPlain(address: String, port: Int) = port == DNS_PORT && address in servers

        /**
         * Before Android 11 netd never hands its sockets to the app that asked (resolv_tag_socket), so an app named
         * there is one with a resolver of its own, as Chrome is, and says nothing of the system's queries.
         */
        fun onOwner(uid: Int, address: String, port: Int) {
            if (sdk < Build.VERSION_CODES.R || appsNamed || uid < Process.FIRST_APPLICATION_UID || !isPlain(address, port)) return
            appsNamed = true
            onAppsNamed()
        }

        /** Whether a connection without a named owner may be netd's query. */
        fun allows(protocol: Int, address: String, port: Int): Boolean = when {
            isPlain(address, port) -> !appsNamed || privateDnsHost()
            port == DNS_OVER_TLS_PORT -> protocol == TCP && privateDnsHost()
            else -> false
        }
    }
}
