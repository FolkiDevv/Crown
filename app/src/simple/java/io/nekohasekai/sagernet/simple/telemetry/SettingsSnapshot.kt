package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.SettingsStore
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleType
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * The Снимок настроек (spec «Снимок настроек», `SettingsSnapshotEvent` of openapi.yaml), built from data the caller
 * gathered: pure, so the JVM tests cover every masking rule. Each part says what it lets through:
 * - `settings`: every labelled key ([SnapshotLabels]) with its effective value, masked by its label;
 * - `unlabeled`: how many stored keys have no label (never their names or values);
 * - `split_tunnel`: on/off, through/around the VPN, the packages (ids only, no app names);
 * - `groups`: own subscriptions only, by `sub` hash, without `hwid*` fields, the user agent masked;
 * - `route`: the routing profile in effect by source, rules only counted, only the names of built-in rule-sets;
 * - `selected_server`, `selected_kind`, `ui`.
 * The [canonical] form (keys sorted at every level, no spaces) is what [hash] covers and what is queued.
 */
object SettingsSnapshot {

    /** The content stays under this many bytes, leaving room for the envelope within the 64 KiB event limit. */
    const val MAX_CONTENT_BYTES = 60 * 1024

    /** Packages listed before the list is cut (`packages_total` keeps the full count). */
    const val MAX_PACKAGES = 512

    /** At most this many top-level keys of the user's own JSON, each cut to [MAX_KEY_CHARS]. */
    const val MAX_JSON_KEYS = 32
    const val MAX_KEY_CHARS = 64

    /** A group of an own subscription: its `sub` hash and the stored fields that describe its settings. */
    class Group(
        @JvmField val sub: String,
        @JvmField val archive: Boolean,
        @JvmField val skipAutoUpdate: Boolean,
        @JvmField val autoClearUnavailable: Boolean,
        @JvmField val frontProxy: Boolean,
        @JvmField val landingProxy: Boolean,
        @JvmField val ownRoute: Boolean,
        @JvmField val importSubRoute: Boolean,
        /** `SubscriptionOptions.toJsonString()`: the group's options, defaults omitted. */
        @JvmField val optionsJson: String,
    )

    /** The server the user chose: a server of an own subscription (by name), a Crown auto-selector, or anything else. */
    sealed class Selected {
        class Own(@JvmField val name: String) : Selected()
        object Auto : Selected()
        object Foreign : Selected()
    }

    /** Everything the snapshot is built from. */
    class Input(
        /** The rows of the settings table, key to stored text. */
        @JvmField val rows: Map<String, String>,
        @JvmField val groups: List<Group>,
        /** The routing profile in effect and its source (`builtin | own | foreign | remote | raw | user`), or null. */
        @JvmField val route: RouteProfile?,
        @JvmField val routeSource: String?,
        /** Whether a rule-set entry is a name of the built-in catalog (anything else is only counted). */
        @JvmField val builtinRuleSet: (String) -> Boolean,
        @JvmField val selected: Selected?,
        /** The advanced mode of the simple settings; null when unknown. */
        @JvmField val advanced: Boolean?,
        /** The route name sent: a fixed token (`smart`, `whitelist`) of a built-in one, the name of an own one; else null. */
        @JvmField val routeName: String? = null,
    )

    /** The snapshot content and its hash; null fields never happen: [build] never throws on odd stored values. */
    class Built(@JvmField val content: JSONObject, @JvmField val canonical: String, @JvmField val hash: String) {
        /** The event's own fields: the content and `hash`. */
        fun fields(): JSONObject = JSONObject(canonical).put("hash", hash)
    }

    /**
     * The [Group]s of the own subscriptions among [items] (stored groups; [urlOf] gives "" for an ordinary group):
     * a foreign subscription never gets here, nor an own one without a shortUuid (no `sub` to file it under).
     */
    @JvmStatic
    fun <T> ownGroups(items: List<T>, domains: List<String>, urlOf: (T) -> String, describe: (T, String) -> Group): List<Group> =
        items.mapNotNull { item ->
            val url = urlOf(item)
            if (url.isEmpty() || !OwnSubscriptions.isOwn(url, domains)) return@mapNotNull null
            val short = OwnSubscriptions.shortUuid(url) ?: return@mapNotNull null
            describe(item, OwnSubscriptions.subHash(short))
        }.distinctBy { it.sub }

    // ------------------------------------------------------------------------------------------------ build

    /** The snapshot of [input], shrunk under [MAX_CONTENT_BYTES]; null only when even the shrunk one does not fit. */
    @JvmStatic
    fun build(input: Input): Built? {
        val content = JSONObject()
        content.put("settings", settings(input.rows))
        content.put("unlabeled", input.rows.keys.count { SnapshotLabels.ruleOf(it) == null })
        content.put("split_tunnel", splitTunnel(input.rows))
        content.put("groups", JSONArray().also { array -> input.groups.sortedBy { it.sub }.forEach { array.put(group(it)) } })
        val route = input.route
        if (route != null && input.routeSource != null) content.put("route", route(route, input.routeSource, input.builtinRuleSet, input.routeName))
        when (val selected = input.selected) {
            is Selected.Own -> {
                content.put("selected_kind", "own")
                content.put("selected_server", JSONObject().put("name", selected.name.take(200)))
            }
            Selected.Auto -> content.put("selected_kind", "auto")
            Selected.Foreign -> {
                content.put("selected_kind", "foreign")
                content.put("selected_server", JSONObject().put("foreign", true))
            }
            null -> content.put("selected_kind", "none")
        }
        content.put("ui", ui(input))
        return fit(content)
    }

    /** Shrinks [content] under the limit: packages first, then rule-set names, then groups from the end. */
    private fun fit(content: JSONObject): Built? {
        var canonical = canonical(content)
        fun fits() = canonical.toByteArray(Charsets.UTF_8).size <= MAX_CONTENT_BYTES
        if (!fits()) {
            content.getJSONObject("split_tunnel").put("packages", JSONArray())
            content.put("truncated", true)
            canonical = canonical(content)
        }
        if (!fits()) {
            content.optJSONObject("route")?.put("rule_sets", JSONArray())
            canonical = canonical(content)
        }
        val groups = content.getJSONArray("groups")
        while (!fits() && groups.length() > 0) {
            groups.remove(groups.length() - 1)
            canonical = canonical(content)
        }
        if (!fits()) return null
        return Built(content, canonical, sha256(canonical))
    }

    // ------------------------------------------------------------------------------------------------ settings

    private fun settings(rows: Map<String, String>): JSONObject {
        val out = JSONObject()
        for ((key, rule) in SnapshotLabels.REGISTRY) {
            if (rule.label == SnapshotLabel.SKIP) continue
            val setting = SettingsRegistry.find(key) ?: continue
            val value = rows[key]?.let(setting::decode) ?: setting.default
            out.put(key, shown(rule, value, setting.default))
        }
        for (table in listOf(SnapshotLabels.KEYS, SnapshotLabels.CROWN)) {
            for ((key, rule) in table) {
                if (rule.label == SnapshotLabel.SKIP) continue
                out.put(key, shown(rule, decode(rule, rows[key]) ?: rule.default, rule.default))
            }
        }
        return out
    }

    /** The raw text of a key outside the registry, decoded as [SnapshotRule.type]; null when absent or unreadable. */
    private fun decode(rule: SnapshotRule, raw: String?): Any? {
        if (raw == null) return null
        return when (rule.type) {
            SnapshotType.BOOL -> SettingsStore.decodeBoolean(raw)
            SnapshotType.INT -> SettingsStore.decodeInt(raw)
            SnapshotType.LONG -> SettingsStore.decodeLong(raw)
            SnapshotType.INT_TEXT -> raw.trim().toIntOrNull()
            SnapshotType.LIST -> SettingsStore.decodeList(raw)
            SnapshotType.STRING, null -> raw
        }
    }

    /** [value] as the snapshot shows it under [rule]. */
    @JvmStatic
    fun shown(rule: SnapshotRule, value: Any?, default: Any?): Any {
        if (rule.label == SnapshotLabel.SEND) return json(value)
        val mask = rule.mask ?: return JSONObject().put("set", isSet(value))
        if (mask == SnapshotMask.SECRET) return JSONObject().put("set", isSet(value))
        // Defaults and built-in variants go as they are: they say nothing about the person.
        if (value == default || value is String && value in rule.builtin) return constant(value)
        return when (mask) {
            SnapshotMask.ADDRESS -> address(value as? String ?: "", list = false)
            SnapshotMask.DNS -> address(value as? String ?: "", list = true)
            SnapshotMask.TEXT -> JSONObject().put("set", isSet(value))
            SnapshotMask.LIST -> JSONObject().put("set", isSet(value)).put("count", count(value))
            SnapshotMask.JSON -> ownJson(value as? String ?: "")
            SnapshotMask.SECRET -> JSONObject().put("set", isSet(value))
        }
    }

    private fun isSet(value: Any?): Boolean = when (value) {
        null -> false
        is String -> value.isNotBlank()
        is Collection<*> -> value.isNotEmpty()
        else -> true
    }

    private fun count(value: Any?): Int = when (value) {
        is Collection<*> -> value.size
        is String -> value.lines().count { it.isNotBlank() }
        else -> 0
    }

    /**
     * A sent value, bounded: settings meant to be sent are short enums, numbers and ids, so a longer text (typed, or
     * restored from a crafted backup) shows only `{"set": true}`, and a list at most [MAX_LIST] such entries.
     */
    private fun json(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Collection<*> -> JSONArray().also { array ->
            value.take(MAX_LIST).forEach { item -> array.put(item?.toString()?.takeIf { it.length <= MAX_TEXT } ?: LONG) }
        }
        is Boolean, is Int, is Long -> value
        else -> value.toString().takeIf { it.length <= MAX_TEXT } ?: JSONObject().put("set", true)
    }

    /** A default or a built-in variant: a constant of the code, sent whole (no [MAX_TEXT] cut). */
    private fun constant(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Collection<*> -> JSONArray(value.map { it?.toString() })
        is Boolean, is Int, is Long -> value
        else -> value.toString()
    }

    /** The longest sent text and the most entries of a sent list. */
    const val MAX_TEXT = 64
    const val MAX_LIST = 32
    private const val LONG = "<long>"

    /** The most servers of a DNS list shown. */
    const val MAX_SERVERS = 8

    /**
     * Only the scheme and host of [text]: never the user, password, port, path, query or fragment; `{"set": true}`
     * when no host can be told apart. A DNS [list] may name several servers separated by commas ([dnsServers]).
     */
    @JvmStatic
    fun address(text: String, list: Boolean): Any {
        val parts = if (list) dnsServers(text) else listOf(text.trim()).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return JSONObject().put("set", false)
        val shown = parts.take(MAX_SERVERS).map { part -> addressParts(part)?.let { (scheme, host) ->
            JSONObject().apply { if (scheme != null) put("scheme", scheme); put("host", host) }
        } ?: JSONObject().put("set", true) }
        return if (shown.size == 1) shown[0] else JSONArray(shown)
    }

    /**
     * The servers of a DNS list. The core splits on every comma (DnsServers.splitDnsAddresses), and so does this for a
     * piece that is a whole server by itself ([SERVER]: no user info, a numeric port). A piece that is not (a password
     * or a query cut at its comma) is glued back; after a URL with a path, query, fragment or user info, also a bare
     * host name, unless it is a plain IP address or `local`/`localhost`. So a comma inside a URL never shows a fragment
     * of it as a host.
     */
    private fun dnsServers(text: String): List<String> {
        // The app's DNS fields refuse user info: an '@' comes only from a restore or a remote change, and a comma
        // inside it must never let a piece of a user name or password start a server. Such a value is one URL.
        if ('@' in text) return listOf(text.trim()).filter { it.isNotEmpty() }
        val servers = ArrayList<String>()
        for (piece in text.split(',')) {
            val trimmed = piece.trim()
            val last = servers.lastOrNull()
            val bareIpv6 = ':' in trimmed && Hosts.parseIpv6(trimmed) != null
            val starts = last == null || (SERVER.matches(trimmed) || bareIpv6) && (!mayHoldComma(last) || "://" in trimmed ||
                bareIpv6 || PLAIN_IP.matches(trimmed) || trimmed.equals("local", true) || trimmed.equals("localhost", true))
            if (starts) servers.add(trimmed) else servers[servers.size - 1] = "$last,$piece"
        }
        return servers.filter { it.isNotEmpty() }
    }

    private val SERVER = Regex("^([a-zA-Z][a-zA-Z0-9+.-]{0,15}://)?(\\[[0-9a-fA-F:.]+]|[A-Za-z0-9.-]+)(:\\d{1,5})?(/[^@]*)?$")
    private val PLAIN_IP = Regex("^(\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:.]+])(:\\d{1,5})?$")

    private fun mayHoldComma(server: String) = server.substringAfter("://").any { it == '/' || it == '?' || it == '#' }

    private val SCHEME = Regex("^[a-z][a-z0-9+.-]{0,15}$")
    private val PORT_PART = Regex("^(:\\d{1,5})?$")

    /**
     * (scheme or null, host) of one address, or null (shown as `{"set": true}`) unless it is unambiguous: the raw text
     * has no '@' (also not as `%40`), no whitespace or control character, and its host is a plain DNS name (ASCII,
     * a trailing dot dropped) or an IP literal (no zone id). Credentials in any position, even where a URL parser would
     * read a user name as the host, therefore never reach the snapshot.
     */
    @JvmStatic
    fun addressParts(text: String): Pair<String?, String>? {
        var rest = text.trim()
        // Non-ASCII too (before lowercase(): U+212A lowercases to an ASCII 'k').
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
        val plain = if (':' in host) Hosts.parseIpv6(host) != null else DNS_NAME.matches(host)
        return if (plain) scheme to host else null
    }

    /** A plain DNS name (also a dotted IPv4): ASCII labels of letters, digits and inner hyphens. */
    private val DNS_NAME = Regex("^(?=.{1,253}\$)[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$")

    /** Own JSON longer than this is not parsed (only `set` and `large` are shown). */
    const val MAX_JSON_CHARS = 64 * 1024

    private val JSON_KEY = Regex("^[a-z][a-z0-9_]{0,31}$")

    /** The user's own JSON: whether it is set, and its snake_case top-level keys (sorted, at most [MAX_JSON_KEYS]). */
    @JvmStatic
    fun ownJson(text: String): JSONObject {
        val out = JSONObject().put("set", text.isNotBlank())
        if (text.isBlank()) return out
        if (text.length > MAX_JSON_CHARS) return out.put("large", true)
        val parsed = try {
            JSONObject(text)
        } catch (e: Exception) {
            return out.put("valid", false)
        } catch (e: StackOverflowError) {
            return out.put("valid", false)
        }
        // sing-box keys are snake_case words; anything else (free text a key can carry) is only counted.
        val (named, other) = parsed.keys().asSequence().toList().partition { JSON_KEY.matches(it) }
        out.put("keys", JSONArray(named.toSortedSet().take(MAX_JSON_KEYS)))
        if (other.isNotEmpty()) out.put("keys_other", other.size)
        return out
    }

    // ------------------------------------------------------------------------------------------------ sections

    private fun splitTunnel(rows: Map<String, String>): JSONObject {
        val rule = SnapshotLabels.KEYS
        val proxyApps = decode(rule.getValue(Key.PROXY_APPS), rows[Key.PROXY_APPS]) as? Boolean ?: false
        val bypass = decode(rule.getValue(Key.BYPASS_MODE), rows[Key.BYPASS_MODE]) as? Boolean ?: true
        val packages = packages(rows[Key.INDIVIDUAL].orEmpty())
        return JSONObject()
            .put("proxy_apps", proxyApps)
            .put("bypass", bypass)
            .put("packages", JSONArray(packages.take(MAX_PACKAGES)))
            .put("packages_total", packages.size)
    }

    private val PACKAGE = Regex("^[A-Za-z0-9_.]{1,255}$")

    /** The package ids of `individual` (one per line), sorted, duplicates and anything that is not a package id gone. */
    @JvmStatic
    fun packages(text: String): List<String> =
        text.lineSequence().map { it.trim() }.filter { PACKAGE.matches(it) }.toSortedSet().toList()

    private val HWID_OPTIONS = setOf("hwid", "hwid_os", "hwid_os_version", "hwid_model")

    private fun group(group: Group): JSONObject {
        val stored = try {
            JSONObject(group.optionsJson)
        } catch (e: Exception) {
            JSONObject()
        }
        return JSONObject()
            .put("sub", group.sub)
            .put("archive", group.archive)
            .put("skip_auto_update", group.skipAutoUpdate)
            .put("auto_clear_unavailable", group.autoClearUnavailable)
            .put("front_proxy", group.frontProxy)
            .put("landing_proxy", group.landingProxy)
            .put("own_route", group.ownRoute)
            .put("import_sub_route", group.importSubRoute)
            .put("options", groupOptions(stored))
    }

    private val COUNTRY_FILTER = Regex("^!?[A-Z]{2}(,!?[A-Z]{2}){0,49}$")
    private val TYPE_ID = Regex("^[a-z0-9_-]{1,32}$")

    /**
     * A group's options without `hwid*`: switches and numbers as they are, the normalized country filter and protocol
     * ids when they look like that, any other text (user agent, name filters) only `{"set": true}`.
     */
    private fun groupOptions(stored: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in stored.keys().asSequence().toList()) {
            if (key in HWID_OPTIONS) continue
            val value = stored.opt(key)
            out.put(key.take(MAX_KEY_CHARS), when {
                value is Boolean || value is Int || value is Long -> value
                key == "country_filter" && value is String && COUNTRY_FILTER.matches(value) -> value
                key == "type_exclude" && value is JSONArray -> JSONArray().also { ids ->
                    for (i in 0 until minOf(value.length(), MAX_LIST)) value.optString(i).takeIf { TYPE_ID.matches(it) }?.let(ids::put)
                }
                else -> JSONObject().put("set", true)
            })
        }
        return out
    }

    private fun matcher(name: String, uses: (RouteRule) -> Boolean) = name to uses

    /** The rule matchers counted per kind (how many rules use each), never their values. */
    private val MATCHERS: List<Pair<String, (RouteRule) -> Boolean>> = listOf(
        matcher("domain") { it.domain.isNotEmpty() },
        matcher("domain_suffix") { it.domain_suffix.isNotEmpty() },
        matcher("domain_keyword") { it.domain_keyword.isNotEmpty() },
        matcher("domain_regex") { it.domain_regex.isNotEmpty() },
        matcher("ip_cidr") { it.ip_cidr.isNotEmpty() },
        matcher("ip_is_private") { it.ip_is_private },
        matcher("source_ip_cidr") { it.source_ip_cidr.isNotEmpty() },
        matcher("port") { it.port.isNotEmpty() || it.port_range.isNotEmpty() },
        matcher("source_port") { it.source_port.isNotEmpty() || it.source_port_range.isNotEmpty() },
        matcher("rule_set") { it.rule_set.isNotEmpty() },
        matcher("package_name") { it.package_name.isNotEmpty() || it.package_name_regex.isNotEmpty() },
        matcher("process") { it.process_name.isNotEmpty() || it.process_path.isNotEmpty() || it.process_path_regex.isNotEmpty() },
        matcher("network") { it.network.isNotEmpty() || it.protocol.isNotEmpty() || it.network_type.isNotEmpty() },
        matcher("wifi") { it.wifi_ssid.isNotEmpty() || it.wifi_bssid.isNotEmpty() },
    )

    private val ACTIONS = setOf("route-options", "reject", "hijack-dns", "sniff", "resolve")

    private fun outboundName(id: Long): String = when (id) {
        OutboundIds.PROXY -> "proxy"
        OutboundIds.DIRECT -> "direct"
        OutboundIds.BLOCK -> "block"
        OutboundIds.WARP_BYPASS -> "warp_bypass"
        else -> "server"
    }

    /** The routing profile by [source]: counts and built-in rule-set names only, and [name] when given. */
    @JvmStatic
    fun route(profile: RouteProfile, source: String, builtinRuleSet: (String) -> Boolean, name: String? = null): JSONObject {
        val types = JSONObject()
        val matchers = JSONObject()
        val actions = JSONObject()
        val builtin = sortedSetOf<String>()
        var otherSets = 0
        var disabled = 0
        var remote = 0
        for (rule in profile.rules) {
            if (rule.disabled) disabled++
            if (rule.remote) remote++
            val token = RuleType.ofId(rule.type).token
            types.put(token, types.optInt(token) + 1)
            // Only the actions sing-box knows: anything else a crafted profile carries is "other".
            val action = when (val a = rule.effectiveAction().ifEmpty { "route" }) {
                "route", "bypass" -> a + ":" + outboundName(rule.outbound_id)
                in ACTIONS -> a
                else -> "other"
            }
            actions.put(action, actions.optInt(action) + 1)
            for ((name, uses) in MATCHERS) if (uses(rule)) matchers.put(name, matchers.optInt(name) + 1)
            for (entry in rule.rule_set) {
                val name = entry.trim()
                if (name.isEmpty()) continue
                if (builtinRuleSet(name)) builtin.add(name) else otherSets++
            }
        }
        val out = JSONObject()
            .put("source", source)
            .put("rules", profile.rules.size)
            .put("types", types)
            .put("matchers", matchers)
            .put("actions", actions)
            .put("disabled", disabled)
            .put("remote_rules", remote)
            .put("rule_sets", JSONArray(builtin.toList()))
            .put("rule_sets_other", otherSets)
            .put("default_outbound", outboundName(profile.default_outbound_id))
            .put("custom_dns", profile.custom_dns)
            .put("auto_update", profile.auto_update)
        if (name != null) out.put("name", name.take(200))
        return out
    }

    private fun ui(input: Input): JSONObject {
        val rows = input.rows
        fun key(table: Map<String, SnapshotRule>, key: String): Any {
            val rule = table.getValue(key)
            return json(decode(rule, rows[key]) ?: rule.default)
        }
        return JSONObject()
            .put("advanced", input.advanced ?: JSONObject.NULL)
            // The interface is never remembered: every launch opens the simple one (SimpleUi).
            .put("launch", "simple")
            .put("traffic_mode", key(SnapshotLabels.CROWN, TrafficModes.KEY_MODE))
            .put("language", key(SnapshotLabels.KEYS, Key.APP_LANGUAGE))
            .put("theme", key(SnapshotLabels.KEYS, Key.APP_THEME))
            .put("night_theme", key(SnapshotLabels.KEYS, Key.NIGHT_THEME))
            .put("service_mode", key(SnapshotLabels.KEYS, Key.SERVICE_MODE))
    }

    // ------------------------------------------------------------------------------------------------ canonical form

    /** [value] as JSON with the keys of every object sorted and no spaces: the same content always gives the same text. */
    @JvmStatic
    fun canonical(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null, JSONObject.NULL -> out.append("null")
            is JSONObject -> {
                out.append('{')
                value.keys().asSequence().toSortedSet().forEachIndexed { index, key ->
                    if (index > 0) out.append(',')
                    out.append(JSONObject.quote(key)).append(':')
                    write(out, value.opt(key))
                }
                out.append('}')
            }
            is JSONArray -> {
                out.append('[')
                for (index in 0 until value.length()) {
                    if (index > 0) out.append(',')
                    write(out, value.opt(index))
                }
                out.append(']')
            }
            is String -> out.append(JSONObject.quote(value))
            is Boolean, is Int, is Long -> out.append(value.toString())
            is Number -> out.append(JSONObject.numberToString(value))
            else -> out.append(JSONObject.quote(value.toString()))
        }
    }

    @JvmStatic
    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
