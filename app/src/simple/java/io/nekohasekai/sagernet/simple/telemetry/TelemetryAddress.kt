package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.outbound.link.Hosts
import org.json.JSONObject

/**
 * The one rule of the telemetry for an address or a link the user or a provider wrote (a DNS server, a URL): it is
 * reported by its scheme and host only, and only when that is unambiguous. Anything else is reported as merely set.
 *
 * Reportable only when:
 * - the raw text has no `@` (also not as `%40`), no whitespace, control or non-ASCII character;
 * - its host is a plain ASCII DNS name (punycode allowed, a trailing dot dropped, no `_`) or an IP literal without a
 *   zone id.
 *
 * So credentials in any position never get out, even where a URL parser would read a user name as the host
 * (`https://user:1234/a/b@host/q`). The port, path, query and fragment are never reported.
 */
object TelemetryAddress {

    private val SCHEME = Regex("^[a-z][a-z0-9+.-]{0,15}$")
    private val PORT_PART = Regex("^(:\\d{1,5})?$")

    /** A plain DNS name (also a dotted IPv4): ASCII labels of letters, digits and inner hyphens. */
    private val DNS_NAME = Regex("^(?=.{1,253}\$)[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$")

    /** (scheme or null, host) of [raw], or null when it is not reportable (see the class). */
    @JvmStatic
    fun parts(raw: String): Pair<String?, String>? {
        var rest = raw.trim()
        // Non-ASCII is checked before lowercase(): U+212A (Kelvin sign) lowercases to an ASCII 'k'.
        if (rest.isEmpty() || rest.any { it == '@' || it.isWhitespace() || it.isISOControl() || it.code > 127 } ||
            rest.contains("%40", ignoreCase = true)
        ) return null
        var scheme: String? = null
        val mark = rest.indexOf("://")
        if (mark >= 0) {
            scheme = rest.substring(0, mark).lowercase().takeIf { SCHEME.matches(it) } ?: return null
            rest = rest.substring(mark + 3)
        }
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' || it == '\\' }
        val authority = if (end >= 0) rest.substring(0, end) else rest
        val host = when {
            authority.startsWith("[") -> {
                val close = authority.indexOf(']').takeIf { it > 0 } ?: return null
                if (!PORT_PART.matches(authority.substring(close + 1))) return null
                authority.substring(1, close)
            }
            authority.count { it == ':' } == 1 -> {
                if (!PORT_PART.matches(":" + authority.substringAfter(':'))) return null
                authority.substringBefore(':')
            }
            else -> authority
        }.lowercase().removeSuffix(".")
        // A zone id ('%') fails both: parseIpv6 takes only hex, ':' and '.'.
        val plain = if (':' in host) Hosts.parseIpv6(host) != null else DNS_NAME.matches(host)
        return if (plain) scheme to host else null
    }

    /**
     * [raw] for an event: `{"scheme": …, "host": …}` (no `scheme` without one), `{"set": true}` when it is not
     * reportable, `{"set": false}` when it is empty.
     */
    @JvmStatic
    fun json(raw: String): JSONObject {
        if (raw.isBlank()) return JSONObject().put("set", false)
        val (scheme, host) = parts(raw) ?: return JSONObject().put("set", true)
        return JSONObject().apply { if (scheme != null) put("scheme", scheme); put("host", host) }
    }
}
