package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.group.DeviceDetails
import io.nekohasekai.sagernet.group.RequestIdentity
import io.nekohasekai.sagernet.ktx.Logs
import okhttp3.HttpUrl

/**
 * What telemetry knows about the build and the own subscriptions (openspec add-proactive-telemetry, design D2, D6,
 * D11), for both processes and both interfaces: it reads only BuildConfig, `sager_net.db` and the settings, never
 * SimpleConfig, and never throws into the caller. Without a backend address every answer is "no" or empty, so the
 * app behaves as a build without telemetry.
 */
object Telemetry {

    @JvmStatic
    val config: TelemetryConfig by lazy {
        TelemetryConfig.parse(BuildConfig.TELEMETRY_URL, BuildConfig.TELEMETRY_DOMAINS, BuildConfig.TELEMETRY_KEYS)
    }

    /** The build has a backend address (and with it, by the build's check, at least one own domain). */
    @JvmStatic
    val configured: Boolean get() = config.configured

    /** `https://host[:port]` of the backend, "" without telemetry. */
    @JvmStatic
    fun backendUrl(): String = config.url

    /** The backend host for the core route rule, "" without telemetry. */
    @JvmStatic
    fun backendHost(): String = config.host

    /** The public keys of remote changes, empty without telemetry. */
    @JvmStatic
    fun keys(): List<TelemetryKey> = config.keys

    /** The subscription URL [url] belongs to an own subscription (its host is one of the build's hosts). */
    @JvmStatic
    fun isOwnSubscriptionUrl(url: String): Boolean = config.configured && OwnSubscriptions.isOwn(url, config.domainHashes)

    @JvmStatic
    fun isOwnSubscription(group: ProxyGroup): Boolean = group.isSubscription && isOwnSubscriptionUrl(group.url)

    /** The effective HWID of [group]'s requests, as [RequestIdentity.resolve] gives it. */
    @JvmStatic
    fun effectiveHwid(group: ProxyGroup): String =
        OwnSubscriptions.effectiveHwid(DeviceDetails.get(), DataStore.subCustomHwidParams, group.subOptions.hwid)

    /**
     * The identity pairs `{sub, hwid}` of all own subscriptions on the device, archived groups included; empty
     * without telemetry, without an own subscription, or when the database cannot be read. Blocking: off the main
     * thread.
     */
    @JvmStatic
    fun identities(): List<TelemetryIdentity> {
        if (!config.configured) return emptyList()
        return try {
            OwnSubscriptions.identities(SagerDatabase.groupDao.allGroups(), config.domainHashes, { it.url }, ::effectiveHwid)
        } catch (e: Exception) {
            Logs.w(e)
            emptyList()
        }
    }

    /**
     * At least one own subscription is stored: true or false, or null when the database could not be read (never take
     * that for "none": a farewell would follow). False without telemetry. Blocking: off the main thread.
     */
    @JvmStatic
    fun hasOwnSubscription(): Boolean? {
        if (!config.configured) return false
        return try {
            SagerDatabase.groupDao.allGroups().any(::isOwnSubscription)
        } catch (e: Throwable) {
            android.util.Log.w(TelemetryQueue.TAG, "own subscriptions not read", e)
            null
        }
    }

    /**
     * The per-hop headers of a subscription request to [url] (SubscriptionFetch, `HttpGetOptions.hopHeaders`): an
     * own subscription whose switches send no HWID adds `x-hwid` to each hop whose host is own (spec «Идентичность
     * Устройства в телеметрии»). Null for any other request, and without telemetry: the request stays as it was.
     */
    @JvmStatic
    fun subscriptionHopHeaders(url: String, identity: RequestIdentity): ((HttpUrl) -> List<Pair<String, String>>)? {
        if (!config.configured) return null
        val domainHashes = config.domainHashes
        val hwid = try {
            OwnSubscriptions.forcedHwid(url, identity, domainHashes)
        } catch (e: Exception) {
            Logs.w(e)
            null
        } ?: return null
        return { hop -> OwnSubscriptions.hopHeaders(hop.host, hwid, domainHashes) }
    }
}
