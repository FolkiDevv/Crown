package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.group.DeviceDetails
import io.nekohasekai.sagernet.group.RequestIdentity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

/**
 * One identity pair of telemetry (spec telemetry, «Идентичность Устройства в телеметрии»): [sub] is
 * `sha256("crown-telemetry:" + shortUuid)` in 64 lowercase hex digits, [hwid] the effective HWID of that own
 * subscription, the one its requests send in `x-hwid`.
 */
data class TelemetryIdentity(val sub: String, val hwid: String)

/**
 * The pure rules of an own subscription (GLOSSARY «Своя подписка»): its host, matched against the build's host hashes,
 * its shortUuid, hash and effective HWID, and the HWID headers of its requests. No Android or database access here;
 * [Telemetry] feeds them the build values and the stored groups.
 */
object OwnSubscriptions {

    const val HASH_PREFIX = "crown-telemetry:"

    /** The prefix of a host hash ([domainHash]). */
    const val DOMAIN_HASH_PREFIX = "crown-domain:"

    /**
     * The last path segments of a Remnawave subscription URL that name a client format, not the user:
     * `/<shortUuid>/<client type>` (assumptions.md 3).
     */
    private val CLIENT_TYPES = setOf(
        "json", "v2ray-json", "xray-json", "mihomo", "clash", "stash", "singbox", "singbox-legacy", "info",
    )

    private val SHORT_UUID = Regex("[A-Za-z0-9._~-]{1,128}")

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    /**
     * The host the request to [url] goes to: the same OkHttp parser `httpGet` uses, so a URL cannot look own here and
     * reach another host. Null for anything but an http(s) URL (a `content://` subscription is never own).
     */
    @JvmStatic
    fun hostOf(url: String): String? = url.trim().toHttpUrlOrNull()?.host?.removeSuffix(".")?.takeIf { it.isNotEmpty() }

    @JvmStatic
    fun isIpLiteral(host: String): Boolean = ':' in host || IPV4.matches(host)

    /**
     * `sha256("crown-domain:" + host)` in 64 lowercase hex digits, [host] as [hostOf] gives it. The build hashes its
     * hosts the same way (buildSrc `TelemetryBuildValues.domainHash`), so the APK never names them.
     */
    @JvmStatic
    fun domainHash(host: String): String = sha256Hex(DOMAIN_HASH_PREFIX + host)

    /** [host] is exactly one of the hosts behind [domainHashes]; its subdomains are not. */
    @JvmStatic
    fun hostMatches(host: String, domainHashes: List<String>): Boolean =
        domainHashes.isNotEmpty() && domainHash(host) in domainHashes

    @JvmStatic
    fun isOwn(url: String, domainHashes: List<String>): Boolean =
        domainHashes.isNotEmpty() && hostOf(url)?.let { hostMatches(it, domainHashes) } == true

    /** The shortUuid of a Remnawave subscription URL: its last path segment, or the one before a client type. */
    @JvmStatic
    fun shortUuid(url: String): String? {
        val segments = url.trim().toHttpUrlOrNull()?.pathSegments?.filter { it.isNotEmpty() } ?: return null
        val last = segments.lastOrNull() ?: return null
        val candidate = if (last.lowercase() in CLIENT_TYPES && segments.size >= 2) segments[segments.size - 2] else last
        return candidate.takeIf { SHORT_UUID.matches(it) }
    }

    /** `sha256("crown-telemetry:" + shortUuid)`, 64 lowercase hex digits (design D11). */
    @JvmStatic
    fun subHash(shortUuid: String): String = sha256Hex(HASH_PREFIX + shortUuid)

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * The HWID a subscription request sends: the device's, under `sub_custom_hwid_params`, under the group's own
     * `hwid` option. The same steps as [RequestIdentity.resolve] for the `hwid` field; keep both in step.
     */
    @JvmStatic
    fun effectiveHwid(device: DeviceDetails, customParams: String, groupHwid: String): String {
        val hwid = RequestIdentity.applyCustomHwidParams(device, customParams).hwid
        return if (RequestIdentity.usableHeaderValue(groupHwid)) groupHwid else hwid
    }

    /**
     * The identity pairs of the own subscriptions among [items], in their order and without repeats. An own
     * subscription without a shortUuid or a usable HWID has no pair; foreign ones never appear. [hwidOf] is only
     * asked for own subscriptions.
     */
    @JvmStatic
    fun <T> identities(items: List<T>, domainHashes: List<String>, urlOf: (T) -> String, hwidOf: (T) -> String): List<TelemetryIdentity> {
        val out = LinkedHashSet<TelemetryIdentity>()
        for (item in items) {
            val url = urlOf(item)
            if (!isOwn(url, domainHashes)) continue
            val shortUuid = shortUuid(url) ?: continue
            val hwid = hwidOf(item)
            if (!RequestIdentity.usableHeaderValue(hwid)) continue
            out.add(TelemetryIdentity(subHash(shortUuid), hwid))
        }
        return out.toList()
    }

    /**
     * The `x-hwid` value a request of the subscription [url] must add although the switches send no HWID headers
     * (spec «Идентичность Устройства в телеметрии»): only for an own subscription, only when [identity] sends none
     * (`sub_send_hwid` off, or the group's override off), and only a usable value. Null: nothing to add.
     */
    @JvmStatic
    fun forcedHwid(url: String, identity: RequestIdentity, domainHashes: List<String>): String? {
        if (identity.sendHwid || !isOwn(url, domainHashes)) return null
        return identity.device.hwid.takeIf { RequestIdentity.usableHeaderValue(it) }
    }

    /**
     * The forced header for one hop of that request, redirects included: only while the hop's own host is own, so a
     * redirect to another host never carries the HWID the user did not let out. Just `x-hwid`: the device headers
     * stay with the switches.
     */
    @JvmStatic
    fun hopHeaders(hopHost: String, hwid: String, domainHashes: List<String>): List<Pair<String, String>> =
        if (hostMatches(hopHost.lowercase().removeSuffix("."), domainHashes)) listOf(HWID_HEADER to hwid) else emptyList()

    const val HWID_HEADER = "x-hwid"
}
