package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** `select_server`'s target: an own server by its exact name, or the Автовыбор сервера ([name] null). */
data class RemoteServer(val name: String?) {
    val auto: Boolean get() = name == null
}

/** One action of a change, in the order of [RemoteChangeCheck.ACTIONS]. */
data class RemoteAction(val action: String, val server: RemoteServer? = null)

/** `settings.split_tunnel`: only the fields the operator changed. */
data class RemoteSplit(val enabled: Boolean?, val bypass: Boolean?, val packages: List<String>?)

/** `settings`: only the fields the operator changed (null: not in the change). */
data class RemoteSettings(
    val trafficMode: String? = null,
    val remoteDns: String? = null,
    val directDns: String? = null,
    val mtu: Int? = null,
    val vpnIpv6: Boolean? = null,
    val split: RemoteSplit? = null,
    val subAutoUpdate: Int? = null,
) {
    val empty: Boolean
        get() = trafficMode == null && remoteDns == null && directDns == null && mtu == null && vpnIpv6 == null &&
            split == null && subAutoUpdate == null
}

/** A verified, parsed and checked Удалённое изменение. */
data class RemoteChange(
    val id: String,
    val n: Long,
    val sub: String,
    val hwid: String,
    val iat: Long,
    val exp: Long,
    val kid: String,
    val settings: RemoteSettings,
    val actions: List<RemoteAction>,
) {
    fun has(action: String): Boolean = actions.any { it.action == action }
}

/** What the client knows when it checks a change (README "Client check"). */
class RemoteCheckState(
    @JvmField val keys: List<TelemetryKey>,
    /** The current pairs of the device's own subscriptions. */
    @JvmField val pairs: List<TelemetryIdentity>,
    /** The highest `n` accepted for a HWID (0 when nothing is stored for it). */
    @JvmField val lastN: (hwid: String) -> Long,
    /** The id is in the history (accepted before). */
    @JvmField val known: (id: String) -> Boolean,
    /** Wall clock, ms. */
    @JvmField val nowMs: Long,
    /** Names of the servers of the own subscriptions. */
    @JvmField val ownServers: Set<String>,
)

/** The verdict of [RemoteChangeCheck.check]; a rejection carries what the unsigned or parsed parts could give. */
sealed class RemoteVerdict {
    data class Accepted(val change: RemoteChange) : RemoteVerdict()

    data class Rejected(val reason: String, val kid: String, val id: String? = null, val n: Long? = null) : RemoteVerdict()
}

/**
 * The client check of an Удалённое изменение, in the order of crown-telemetry `contract/vectors/README.md` ("Client
 * check", "Value rules"; design D7): signature → parse → pair → `n`/known id → `exp` → values. The first failure gives
 * the `remote_change_result` reason. Pure: no Android, no database; every vector of the backend runs through it.
 */
object RemoteChangeCheck {

    const val BAD_SIGNATURE = "bad_signature"
    const val INVALID_VALUE = "invalid_value"
    const val IDENTITY_MISMATCH = "identity_mismatch"
    const val REPLAY = "replay"
    const val EXPIRED = "expired"
    const val NOT_REMOTE = "not_remote"

    /** `exp` tolerance by the wall clock. */
    const val EXP_TOLERANCE_MS = 24 * 60 * 60 * 1000L

    // value-rules.json (rules_version 1)
    val SETTINGS_KEYS = listOf("traffic_mode", "remote_dns", "direct_dns", "mtu", "vpn_ipv6", "split_tunnel", "sub_auto_update")
    val SPLIT_KEYS = listOf("enabled", "bypass", "packages")
    val ACTION_KEYS = listOf("action", "server")
    val SERVER_KEYS = listOf("name", "auto")
    val TRAFFIC_MODES = listOf("auto", "smart", "whitelist", "apps")
    val DNS_BUILTIN = listOf("local", "localhost", "dhcp://auto")
    val DNS_SCHEMES = listOf("https", "tls", "udp")
    val DNS_PATH_SCHEMES = listOf("https")
    const val DNS_MAX_LENGTH = 512
    const val MTU_MIN = 1280
    const val MTU_MAX = 9000
    const val SUB_AUTO_UPDATE_MIN = 30
    const val SUB_AUTO_UPDATE_MAX = 10080
    const val PACKAGES_MAX = 500
    const val PACKAGE_MAX_LENGTH = 256
    const val SERVER_NAME_MAX = 200

    const val UPDATE_SUBSCRIPTION = "update_subscription"
    const val RECONNECT = "reconnect"
    const val SELECT_SERVER = "select_server"
    const val RUN_REPAIR = "run_repair"
    const val SEND_LOG = "send_log"

    /** The actions, in the one order they may come in and run in. */
    val ACTIONS = listOf(UPDATE_SUBSCRIPTION, RECONNECT, SELECT_SERVER, RUN_REPAIR, SEND_LOG)

    private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @JvmStatic
    fun check(signed: TelemetryProtocol.SignedChange, state: RemoteCheckState): RemoteVerdict {
        // 1. Signature over the decoded bytes, before anything is parsed.
        val bytes = RemoteSignature.verifiedPayload(signed, state.keys)
            ?: return peek(signed.payload).let { (id, n) -> RemoteVerdict.Rejected(BAD_SIGNATURE, signed.kid, id, n) }
        // 2. Parse those same bytes.
        val payload = parseObject(bytes) ?: return RemoteVerdict.Rejected(INVALID_VALUE, signed.kid)
        val id = payload.opt("id") as? String
        val idOk = id != null && UUID.matches(id)
        val n = integer(payload.opt("n"))
        val sub = payload.opt("sub") as? String
        val hwid = payload.opt("hwid") as? String
        val iat = integer(payload.opt("iat"))
        val exp = integer(payload.opt("exp"))
        val author = payload.opt("author_tag") as? String
        if (!idOk || n == null || n < 1 || sub == null || hwid == null || iat == null || exp == null || author == null) {
            return RemoteVerdict.Rejected(INVALID_VALUE, signed.kid, id.takeIf { idOk }, n?.takeIf { it >= 1 })
        }
        id!!
        fun reject(reason: String) = RemoteVerdict.Rejected(reason, signed.kid, id, n)
        // 3. Bound to one of the device's current own pairs.
        if (state.pairs.none { it.sub == sub && it.hwid == hwid }) return reject(IDENTITY_MISMATCH)
        // 4. Above last_n of the HWID (across all its pairs) and not accepted before.
        if (n <= state.lastN(hwid) || state.known(id)) return reject(REPLAY)
        // 5. exp + 24 h ≥ now.
        if (exp + EXP_TOLERANCE_MS < state.nowMs) return reject(EXPIRED)
        // 6. Value rules, keys first.
        val outcome = values(payload.opt("settings"), payload.has("settings"), payload.opt("actions"), payload.has("actions"), state.ownServers)
        return when (outcome) {
            is Values.Bad -> reject(outcome.reason)
            is Values.Good -> RemoteVerdict.Accepted(RemoteChange(id, n, sub, hwid, iat, exp, signed.kid, outcome.settings, outcome.actions))
        }
    }

    /**
     * The `id` and `n` of a payload whose signature failed, for the one `bad_signature` result per change (spec «Подпись
     * Удалённого изменения»): read from the unverified bytes only when the id has the strict UUID form and `n` is an
     * integer ≥ 1; never used for anything else.
     */
    @JvmStatic
    fun peek(payload: String): Pair<String?, Long?> = try {
        val json = RemoteBase64.standard(payload)?.let(::parseObject)
        (json?.opt("id") as? String)?.takeIf { UUID.matches(it) } to integer(json?.opt("n"))?.takeIf { it >= 1 }
    } catch (e: Exception) {
        null to null
    }

    /** The bytes as strict UTF-8 holding one JSON object and nothing after it; null otherwise. */
    private fun parseObject(bytes: ByteArray): JSONObject? = try {
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        val tokener = JSONTokener(text)
        val value = tokener.nextValue()
        if (value is JSONObject && tokener.nextClean() == 0.toChar()) value else null
    } catch (e: CharacterCodingException) {
        null
    } catch (e: Exception) {
        null
    }

    /** A JSON integer (not `1.0`, not `"1"`, not beyond a long); null otherwise. */
    @JvmStatic
    fun integer(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is BigInteger -> if (value.bitLength() < 64) value.toLong() else null
        else -> null
    }

    private sealed class Values {
        class Bad(val reason: String) : Values()
        class Good(val settings: RemoteSettings, val actions: List<RemoteAction>) : Values()
    }

    private fun JSONObject.keyList(): List<String> = keys().asSequence().toList()

    private fun values(settings: Any?, hasSettings: Boolean, actions: Any?, hasActions: Boolean, own: Set<String>): Values {
        // Keys of every object present first: any key or action name outside the closed lists is not_remote.
        if (settings is JSONObject) {
            if (settings.keyList().any { it !in SETTINGS_KEYS }) return Values.Bad(NOT_REMOTE)
            val split = settings.opt("split_tunnel")
            if (split is JSONObject && split.keyList().any { it !in SPLIT_KEYS }) return Values.Bad(NOT_REMOTE)
        }
        if (actions is JSONArray) {
            for (i in 0 until actions.length()) {
                val item = actions.opt(i) as? JSONObject ?: continue
                if (item.keyList().any { it !in ACTION_KEYS }) return Values.Bad(NOT_REMOTE)
                val name = item.opt("action")
                if (name is String && name !in ACTIONS) return Values.Bad(NOT_REMOTE)
                val server = item.opt("server")
                if (server is JSONObject && server.keyList().any { it !in SERVER_KEYS }) return Values.Bad(NOT_REMOTE)
            }
        }
        val bad = Values.Bad(INVALID_VALUE)
        if (!hasSettings && !hasActions) return bad
        val parsedSettings = if (hasSettings) parseSettings(settings) ?: return bad else RemoteSettings()
        val parsedActions = if (hasActions) parseActions(actions, own) ?: return bad else emptyList()
        return Values.Good(parsedSettings, parsedActions)
    }

    private fun parseSettings(value: Any?): RemoteSettings? {
        if (value !is JSONObject || value.length() == 0) return null
        var result = RemoteSettings()
        for (key in value.keyList()) {
            val v = value.opt(key)
            result = when (key) {
                "traffic_mode" -> result.copy(trafficMode = (v as? String)?.takeIf { it in TRAFFIC_MODES } ?: return null)
                "remote_dns" -> result.copy(remoteDns = (v as? String)?.takeIf(::dnsValid) ?: return null)
                "direct_dns" -> result.copy(directDns = (v as? String)?.takeIf(::dnsValid) ?: return null)
                "mtu" -> result.copy(mtu = integer(v)?.takeIf { it in MTU_MIN..MTU_MAX }?.toInt() ?: return null)
                "vpn_ipv6" -> result.copy(vpnIpv6 = v as? Boolean ?: return null)
                "sub_auto_update" -> result.copy(
                    subAutoUpdate = integer(v)?.takeIf { kotlin.math.abs(it) in SUB_AUTO_UPDATE_MIN..SUB_AUTO_UPDATE_MAX }?.toInt()
                        ?: return null
                )
                "split_tunnel" -> result.copy(split = parseSplit(v) ?: return null)
                else -> return null
            }
        }
        return result
    }

    private fun parseSplit(value: Any?): RemoteSplit? {
        if (value !is JSONObject || value.length() == 0) return null
        var enabled: Boolean? = null
        var bypass: Boolean? = null
        var packages: List<String>? = null
        for (key in value.keyList()) {
            val v = value.opt(key)
            when (key) {
                "enabled" -> enabled = v as? Boolean ?: return null
                "bypass" -> bypass = v as? Boolean ?: return null
                "packages" -> {
                    if (v !is JSONArray || v.length() > PACKAGES_MAX) return null
                    val list = ArrayList<String>(v.length())
                    for (i in 0 until v.length()) {
                        val p = v.opt(i) as? String ?: return null
                        if (!packageValid(p) || p in list) return null
                        list.add(p)
                    }
                    packages = list
                }
                else -> return null
            }
        }
        return RemoteSplit(enabled, bypass, packages)
    }

    private fun parseActions(value: Any?, own: Set<String>): List<RemoteAction>? {
        if (value !is JSONArray || value.length() == 0) return null
        val result = ArrayList<RemoteAction>()
        var lastIndex = -1
        for (i in 0 until value.length()) {
            val item = value.opt(i) as? JSONObject ?: return null
            val name = item.opt("action") as? String ?: return null
            val index = ACTIONS.indexOf(name)
            // Each at most once, in the order of the list.
            if (index <= lastIndex) return null
            lastIndex = index
            val hasServer = item.has("server")
            if ((name == SELECT_SERVER) != hasServer) return null
            val server = if (hasServer) parseServer(item.opt("server"), own) ?: return null else null
            result.add(RemoteAction(name, server))
        }
        return result
    }

    private fun parseServer(value: Any?, own: Set<String>): RemoteServer? {
        if (value !is JSONObject || value.length() != 1) return null
        if (value.has("auto")) return if (value.opt("auto") == true) RemoteServer(null) else null
        val name = value.opt("name") as? String ?: return null
        return if (serverNameValid(name, own)) RemoteServer(name) else null
    }

    // ------------------------------------------------------------------------------------------------ field rules

    @JvmStatic
    fun serverNameValid(name: String, own: Set<String>): Boolean {
        val points = name.codePointCount(0, name.length)
        if (points < 1 || points > SERVER_NAME_MAX) return false
        var i = 0
        while (i < name.length) {
            val cp = name.codePointAt(i)
            if (Character.getType(cp) == Character.CONTROL.toInt()) return false
            i += Character.charCount(cp)
        }
        return name in own
    }

    /** An Android package name: two or more segments `[A-Za-z][A-Za-z0-9_]*`, at most 256 characters. */
    @JvmStatic
    fun packageValid(name: String): Boolean {
        if (name.isEmpty() || name.length > PACKAGE_MAX_LENGTH) return false
        val segments = name.split('.')
        if (segments.size < 2) return false
        return segments.all { s ->
            s.isNotEmpty() && s[0].isAsciiLetter() && s.all { it.isAsciiLetter() || it in '0'..'9' || it == '_' }
        }
    }

    private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

    /** README "Value rules", DNS: a built-in value or `scheme://authority[path]`. */
    @JvmStatic
    fun dnsValid(value: String): Boolean {
        if (value.length > DNS_MAX_LENGTH) return false
        if (value in DNS_BUILTIN) return true
        if (value.any { it.code !in 0x21..0x7E }) return false
        val sep = value.indexOf("://")
        if (sep <= 0) return false
        val scheme = value.substring(0, sep)
        if (scheme !in DNS_SCHEMES) return false
        val rest = value.substring(sep + 3)
        val slash = rest.indexOf('/')
        val authority = if (slash < 0) rest else rest.substring(0, slash)
        val path = if (slash < 0) "" else rest.substring(slash)
        if (path.isNotEmpty()) {
            if (scheme !in DNS_PATH_SCHEMES) return false
            if (path.any { it !in PATH_CHARS }) return false
        }
        if (authority.isEmpty() || '@' in authority) return false
        val host: String
        val port: String?
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return false
            if (!ipv6Valid(authority.substring(1, close))) return false
            val after = authority.substring(close + 1)
            if (after.isEmpty()) return true
            if (!after.startsWith(":")) return false
            return portValid(after.substring(1))
        } else {
            val colon = authority.indexOf(':')
            host = if (colon < 0) authority else authority.substring(0, colon)
            port = if (colon < 0) null else authority.substring(colon + 1)
        }
        if (port != null && !portValid(port)) return false
        return if (host.all { it in '0'..'9' || it == '.' }) ipv4Valid(host) else hostnameValid(host)
    }

    private val PATH_CHARS: Set<Char> =
        (('A'..'Z') + ('a'..'z') + ('0'..'9') + "-._~!$&'()*+,;=:@%/".toList()).toSet()

    private fun portValid(port: String): Boolean {
        if (port.isEmpty() || port.length > 5 || port[0] == '0' || port.any { it !in '0'..'9' }) return false
        return port.toInt() in 1..65535
    }

    internal fun ipv4Valid(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } && (p == "0" || p[0] != '0') && p.toInt() <= 255
        }
    }

    private fun hostnameValid(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        return host.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 && label[0] != '-' && label.last() != '-' &&
                label.all { it.isAsciiLetter() || it in '0'..'9' || it == '-' }
        }
    }

    /** RFC 4291 §2.2 text form (with an embedded IPv4 tail), no zone. */
    internal fun ipv6Valid(text: String): Boolean {
        if (text.isEmpty() || '%' in text) return false
        val doubles = text.split("::")
        if (doubles.size > 2) return false
        fun groups(part: String): List<String>? = if (part.isEmpty()) emptyList() else part.split(':')
        val head = groups(doubles[0]) ?: return false
        val tail = if (doubles.size == 2) groups(doubles[1]) ?: return false else emptyList()
        val all = head + tail
        var count = 0
        for ((i, group) in all.withIndex()) {
            val last = i == all.lastIndex
            // An IPv4 tail ends the address: never before a trailing `::`.
            if (last && '.' in group && (doubles.size == 1 || tail.isNotEmpty())) {
                if (!ipv4Valid(group)) return false
                count += 2
                continue
            }
            if (group.isEmpty() || group.length > 4 || group.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return false
            count++
        }
        return if (doubles.size == 2) count <= 7 else count == 8
    }
}
