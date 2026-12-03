package crown.telemetry

import java.net.URI
import java.net.URISyntaxException
import java.util.Base64

/**
 * The telemetry build values (openspec add-proactive-telemetry, design D2), checked and normalized: the backend
 * address `https://host[:port]`, the own subscription domains and up to two Ed25519 public keys `kid:base64url`.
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

        @JvmField
        val NONE = TelemetryBuildValues("", "", "")

        private val LABEL = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"
        private val HOSTNAME = Regex("$LABEL(\\.$LABEL)*")
        private val IPV4 = Regex("((25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])")
        private val IPV6 = Regex("[0-9a-f:.]*:[0-9a-f:.]*")
        private val KID = Regex("[A-Za-z0-9._-]{1,64}")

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
         * Comma separated host names (a leading `*.` or `.` is dropped: subdomains always count) or IP literals,
         * lowercase, without duplicates. At least one is required with an address: without it no subscription is own.
         */
        @JvmStatic
        fun normalizeDomains(raw: String): String {
            val out = LinkedHashSet<String>()
            for ((index, item) in raw.split(',').withIndex()) {
                var domain = item.trim().lowercase()
                if (domain.isEmpty()) continue
                domain = domain.removePrefix("*.").removePrefix(".").removeSuffix(".")
                if (domain.startsWith("[") && domain.endsWith("]")) domain = domain.substring(1, domain.length - 1)
                val valid = when {
                    domain.contains(':') -> IPV6.matches(domain)
                    IPV4.matches(domain) -> true
                    else -> domain.length <= 253 && HOSTNAME.matches(domain)
                }
                require(valid) { "$DOMAINS_NAME: entry ${index + 1} is not a host name or IP address (use punycode for IDN)" }
                out.add(domain)
            }
            require(out.isNotEmpty()) { "$DOMAINS_NAME is empty while $URL_NAME is set" }
            return out.joinToString(",")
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
