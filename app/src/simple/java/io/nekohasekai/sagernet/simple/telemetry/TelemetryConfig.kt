package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.outbound.link.Base64Strict
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A public Ed25519 key of remote changes (design D7): its `kid` and the raw 32 bytes. */
class TelemetryKey(@JvmField val kid: String, @JvmField val key: ByteArray)

/**
 * The telemetry build values (BuildConfig `TELEMETRY_URL`, `TELEMETRY_DOMAINS`, `TELEMETRY_KEYS`), as the build
 * checked and normalized them (buildSrc `TelemetryBuildValues`). [configured] is false without a backend address;
 * then nothing else counts: no own subscription, no route rule.
 */
class TelemetryConfig private constructor(
    /** `https://host[:port]`, "" = no telemetry. */
    @JvmField val url: String,
    /** The backend host as OkHttp gives it: lowercase, an IPv6 literal without brackets. */
    @JvmField val host: String,
    /** Hashes of the own subscription hosts ([OwnSubscriptions.domainHash]); a host matches only its own hash. */
    @JvmField val domainHashes: List<String>,
    @JvmField val keys: List<TelemetryKey>,
) {
    val configured: Boolean get() = url.isNotEmpty()

    companion object {

        private val HASH = Regex("[0-9a-f]{64}")

        @JvmField
        val NONE = TelemetryConfig("", "", emptyList(), emptyList())

        /**
         * Never throws: an address that does not parse disables telemetry, a host hash or key that does not parse is
         * skipped.
         */
        @JvmStatic
        fun parse(url: String, domains: String, keys: String): TelemetryConfig {
            val parsed = url.trim().takeIf { it.startsWith("https://", ignoreCase = true) }?.toHttpUrlOrNull()
                ?: return NONE
            val host = parsed.host
            if (host.isEmpty()) return NONE
            val hashList = domains.split(',').map { it.trim().lowercase() }.filter { HASH.matches(it) }.distinct()
            val keyList = keys.split(',').mapNotNull { entry ->
                val colon = entry.indexOf(':')
                if (colon <= 0) return@mapNotNull null
                // Not java.util.Base64: it needs API 26 (minSdk 24).
                val bytes = Base64Strict.decode(entry.substring(colon + 1).trim(), urlSafe = true)
                if (bytes == null || bytes.size != 32) null else TelemetryKey(entry.substring(0, colon).trim(), bytes)
            }
            val base = "https://" + parsed.host.let { if (':' in it) "[$it]" else it } +
                if (parsed.port == 443) "" else ":${parsed.port}"
            return TelemetryConfig(base, host, hashList, keyList)
        }
    }
}
