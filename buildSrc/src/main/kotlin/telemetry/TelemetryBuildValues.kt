package crown.telemetry

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Base64

/**
 * The telemetry build values (openspec add-proactive-telemetry, design D2), checked and normalized: the backend
 * address `https://host[:port]`, the hashes of the own subscription hosts and up to two Ed25519 public keys
 * `kid:base64url`.
 * An empty [url] means no telemetry, and then the other two are empty as well.
 *
 * Plain Kotlin without Gradle types: buildSrc turns the [IllegalArgumentException] of [parse] into a failed build,
 * and the app's unit tests compile this same file (app/build.gradle.kts).
 */
class TelemetryBuildValues(val url: String, val domains: String, val keys: String) {

    val enabled: Boolean get() = url.isNotEmpty()

    companion object {
        const val URL_NAME = "CROWN_TELEMETRY_URL (crown.telemetry.url)"
        const val DOMAINS_NAME = "CROWN_TELEMETRY_DOMAINS (crown.telemetry.domains)"
        const val KEYS_NAME = "CROWN_TELEMETRY_KEYS (crown.telemetry.keys)"
        const val MAX_KEYS = 2
        const val KEY_BYTES = 32

        /** A host is stored as `sha256("crown-domain:" + host)`: the build values and the APK never name it. */
        const val DOMAIN_HASH_PREFIX = "crown-domain:"

        @JvmField
        val NONE = TelemetryBuildValues("", "", "")

        private val LABEL = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"
        private val HOSTNAME = Regex("$LABEL(\\.$LABEL)*")
        private val IPV4 = Regex("((25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])")
        private val IPV6 = Regex("[0-9a-f:.]*:[0-9a-f:.]*")
        private val KID = Regex("[A-Za-z0-9._-]{1,64}")

        /** 64 hex digits: never a host name, whose labels are at most 63 characters. */
        private val HASH = Regex("[0-9a-f]{64}")

        /**
         * The values as given (null or blank = not set). Without an address the domains and keys are dropped: the
         * build then behaves like one without telemetry. Throws [IllegalArgumentException] naming the bad value; the
         * message never repeats a value.
         */
        @JvmStatic
        fun parse(url: String?, domains: String?, keys: String?): TelemetryBuildValues {
            val rawUrl = url?.trim().orEmpty()
            if (rawUrl.isEmpty()) return NONE
            return TelemetryBuildValues(
                normalizeUrl(rawUrl),
                normalizeDomains(domains?.trim().orEmpty()),
                normalizeKeys(keys?.trim().orEmpty()),
            )
        }

        /** `https://host[:port]`, lowercase host, no trailing slash. */
        @JvmStatic
        fun normalizeUrl(raw: String): String {
            require(raw.startsWith("https://", ignoreCase = true)) { "$URL_NAME must start with https://" }
            val uri = try {
                URI(raw)
            } catch (e: URISyntaxException) {
                throw IllegalArgumentException("$URL_NAME is not a valid URL")
            }
            // A trailing dot would end up in the core's domain rule, which matches names without one.
            val host = uri.host?.lowercase()?.removeSuffix(".")
            require(!host.isNullOrEmpty()) { "$URL_NAME has no host" }
            require(uri.rawUserInfo == null) { "$URL_NAME must not carry user:password@" }
            require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") { "$URL_NAME must have no path, only https://host[:port]" }
            require(uri.rawQuery == null && uri.rawFragment == null) { "$URL_NAME must have no query or fragment" }
            require(uri.port == -1 || uri.port in 1..65535) { "$URL_NAME has a bad port" }
            return "https://" + host + if (uri.port == -1) "" else ":${uri.port}"
        }

        /**
         * Comma separated own subscription hosts, each either its hash (`sha256("crown-domain:" + host)` in hex, see
         * [domainHash]) or the host itself (a host name or IP literal), which is hashed here. Only the exact host
         * counts, never its subdomains, so a wildcard fails. Gives the lowercase hashes without duplicates; at least
         * one is required with an address: without it no subscription is own.
         */
        @JvmStatic
        fun normalizeDomains(raw: String): String {
            val out = LinkedHashSet<String>()
            for ((index, item) in raw.split(',').withIndex()) {
                val entry = item.trim().lowercase()
                if (entry.isEmpty()) continue
                if (HASH.matches(entry)) {
                    out.add(entry)
                    continue
                }
                val host = normalizeHost(entry)
                require(host != null) {
                    "$DOMAINS_NAME: entry ${index + 1} is not a SHA-256 hash, a host name or an IP address " +
                        "(use punycode for IDN; no wildcards: only the exact host counts)"
                }
                out.add(domainHash(host))
            }
            require(out.isNotEmpty()) { "$DOMAINS_NAME is empty while $URL_NAME is set" }
            return out.joinToString(",")
        }

        /**
         * The host as the app's OkHttp gives it for a URL (lowercase, no trailing dot, an IPv6 literal in its
         * canonical form without brackets); null for anything else.
         */
        @JvmStatic
        fun normalizeHost(entry: String): String? {
            var host = entry.trim().lowercase().removeSuffix(".")
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length - 1)
            return when {
                host.contains(':') -> if (IPV6.matches(host)) canonicalIpv6(host) else null
                IPV4.matches(host) -> host
                host.length <= 253 && HOSTNAME.matches(host) -> host
                else -> null
            }
        }

        /** `sha256("crown-domain:" + host)` in 64 lowercase hex digits; [host] as [normalizeHost] gives it. */
        @JvmStatic
        fun domainHash(host: String): String =
            MessageDigest.getInstance("SHA-256").digest((DOMAIN_HASH_PREFIX + host).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * OkHttp's canonical host of an IPv6 literal (`HttpUrl` host): an IPv4-mapped address becomes dotted IPv4,
         * any other RFC 5952 (lowercase, no leading zeros, the longest run of two or more zero groups as `::`). A
         * bracketed literal is parsed without a DNS lookup.
         */
        private fun canonicalIpv6(literal: String): String? {
            val address = try {
                InetAddress.getByName("[$literal]")
            } catch (e: UnknownHostException) {
                return null
            }
            val bytes = address.address
            if (bytes.size == 4) return address.hostAddress
            var runOffset = -1
            var runLength = 0
            var i = 0
            while (i < bytes.size) {
                val start = i
                while (i < 16 && bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0) i += 2
                val length = i - start
                if (length > runLength && length >= 4) {
                    runOffset = start
                    runLength = length
                }
                i += 2
            }
            val out = StringBuilder()
            i = 0
            while (i < bytes.size) {
                if (i == runOffset) {
                    out.append(':')
                    i += runLength
                    if (i == 16) out.append(':')
                } else {
                    if (i > 0) out.append(':')
                    out.append(Integer.toHexString(((bytes[i].toInt() and 0xff) shl 8) or (bytes[i + 1].toInt() and 0xff)))
                    i += 2
                }
            }
            return out.toString()
        }

        /** Up to [MAX_KEYS] comma separated `kid:base64url` keys of [KEY_BYTES] bytes each, distinct kids; may be empty. */
        @JvmStatic
        fun normalizeKeys(raw: String): String {
            val out = ArrayList<String>()
            val kids = HashSet<String>()
            for ((index, item) in raw.split(',').withIndex()) {
                val entry = item.trim()
                if (entry.isEmpty()) continue
                val number = index + 1
                val colon = entry.indexOf(':')
                require(colon > 0) { "$KEYS_NAME: key $number must be kid:base64url" }
                val kid = entry.substring(0, colon).trim()
                require(KID.matches(kid)) { "$KEYS_NAME: key $number has a bad kid (letters, digits, . _ -, up to 64)" }
                require(kids.add(kid)) { "$KEYS_NAME: key $number repeats a kid" }
                val bytes = try {
                    Base64.getUrlDecoder().decode(entry.substring(colon + 1).trim())
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("$KEYS_NAME: key $number is not base64url")
                }
                require(bytes.size == KEY_BYTES) { "$KEYS_NAME: key $number must decode to $KEY_BYTES bytes, got ${bytes.size}" }
                out.add(kid + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
            }
            require(out.size <= MAX_KEYS) { "$KEYS_NAME: at most $MAX_KEYS keys, got ${out.size}" }
            return out.joinToString(",")
        }
    }
}
