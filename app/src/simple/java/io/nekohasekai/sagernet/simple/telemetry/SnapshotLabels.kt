package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DnsServerHistory
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.SettingsRegistry.Setting
import io.nekohasekai.sagernet.simple.ServiceRestore
import io.nekohasekai.sagernet.simple.SimpleHooks
import io.nekohasekai.sagernet.simple.autoselector.AutoMemory
import io.nekohasekai.sagernet.simple.control.ExternalControl
import io.nekohasekai.sagernet.simple.guard.OwnerGuard
import io.nekohasekai.sagernet.simple.home.AutoRecheck
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.simple.regime.RegimeStore

/** What the Снимок настроек does with a settings key (spec «Снимок настроек»). */
enum class SnapshotLabel(val wire: String) {
    /** The effective value as it is. */
    SEND("send"),

    /** Only what [SnapshotMask] lets through. */
    MASK("mask"),

    /** Never in the snapshot (state, ids, timestamps, history, or a value that only identifies the person). */
    SKIP("skip"),
}

/** How a [SnapshotLabel.MASK] value is shown. Defaults and [SnapshotRule.builtin] values always go as they are. */
enum class SnapshotMask {
    /** `{"set": bool}`: never the value, its length or a hash. */
    SECRET,

    /** An address or URL (or a comma-separated list of them): only scheme and host, never user, port, path or query. */
    ADDRESS,

    /** A DNS server list (comma-separated): [ADDRESS] for each server, at most 8. */
    DNS,

    /** Free text: `{"set": true}`. */
    TEXT,

    /** A list of addresses, ranges or lines: `{"set": true, "count": n}`. */
    LIST,

    /** The user's own JSON: `{"set": bool, "keys": [top-level keys]}`. */
    JSON,
}

/** How the raw text of a key outside [SettingsRegistry] is decoded (DataStore's delegate of that key). */
enum class SnapshotType { BOOL, INT, LONG, STRING, LIST, INT_TEXT }

/**
 * The label of one key. [type] and [default] describe a key outside [SettingsRegistry] (the registry's [Setting]
 * decodes its own); a null [default] means "absent until set" and goes as null.
 */
class SnapshotRule(
    @JvmField val label: SnapshotLabel,
    @JvmField val mask: SnapshotMask? = null,
    @JvmField val type: SnapshotType? = null,
    @JvmField val default: Any? = null,
    @JvmField val builtin: Set<String> = emptySet(),
    /** Why a key is skipped; documentation only. */
    @JvmField val why: String = "",
)

/**
 * The labels `send`/`mask`/`skip` of every settings key (spec «Снимок настроек», design D7: the `remote` mark of C7 goes
 * next to them). One table in Crown code instead of a field on [Setting], so upstream's SettingsRegistry.kt stays
 * untouched (a new upstream key fails SnapshotLabelsTest instead of conflicting on every merge). Three parts:
 * - [REGISTRY]: every [SettingsRegistry] entry, by its key;
 * - [KEYS]: every constant of [Key] (non-setting constants are [SnapshotLabel.SKIP] with a reason);
 * - [CROWN], [CROWN_PREFIXES]: the keys Crown code keeps in the same table.
 * A stored key none of them names is counted in the snapshot's `unlabeled`, never sent.
 */
object SnapshotLabels {

    private fun send() = SnapshotRule(SnapshotLabel.SEND)
    private fun skip(why: String) = SnapshotRule(SnapshotLabel.SKIP, why = why)
    private fun mask(mask: SnapshotMask, builtin: Collection<String> = emptyList()) =
        SnapshotRule(SnapshotLabel.MASK, mask, builtin = builtin.toSet())

    private fun send(type: SnapshotType, default: Any?) = SnapshotRule(SnapshotLabel.SEND, type = type, default = default)
    private fun mask(mask: SnapshotMask, type: SnapshotType, default: Any?, builtin: Collection<String> = emptyList()) =
        SnapshotRule(SnapshotLabel.MASK, mask, type, default, builtin.toSet())

    private const val STATE = "state, not a setting"
    private const val TIME = "a timestamp"
    private const val VIEW = "view state of a screen"
    private val LOCAL_ADDRESSES = listOf(SettingsRegistry.LOOPBACK_ADDRESS, SettingsRegistry.LAN_ADDRESS, "0.0.0.0", "::1", "localhost")

    /** Every [SettingsRegistry] key. */
    @JvmField
    val REGISTRY: Map<String, SnapshotRule> = with(SettingsRegistry) {
        linkedMapOf<Setting<*>, SnapshotRule>(
            // general
            REMEMBER_ENABLE to send(),
            SKIP_DELETE_CONFIRMATION to send(),
            CURRENT_GROUP to skip(VIEW),
            SHOW_CONFIG_SECURITY to send(),
            ALLOW_BETA_UPDATE to send(),
            BACKUP_PARTS to send(),
            // inbound
            INBOUND_SOCKS_PORT to send(),
            INBOUND_ADDRESS to mask(SnapshotMask.ADDRESS, LOCAL_ADDRESSES),
            DISABLE_MIXED_INBOUND to send(),
            RANDOM_INBOUND_PORT to send(),
            INBOUND_AUTH to send(),
            INBOUND_USER to mask(SnapshotMask.SECRET),
            INBOUND_PASS to mask(SnapshotMask.SECRET),
            CUSTOM_INBOUND to mask(SnapshotMask.JSON),
            // tun
            VPN_MTU to send(),
            VPN_IPV6 to send(),
            VPN_TUN_IPV4_CIDR to send(),
            VPN_TUN_IPV6_CIDR to send(),
            DISABLE_PRIVATE_RANGE_BYPASS to send(),
            VPN_PRIVATE_RANGES to mask(SnapshotMask.LIST),
            ENABLE_TUN_ROUTING to send(),
            // routing
            CURRENT_ROUTE_ID to skip("an id; the snapshot's `route` describes the profile"),
            OUTBOUND_DOMAIN_STRATEGY to send(),
            DOMAIN_STRATEGY to send(),
            RULESET_MIRROR to send(),
            ADBLOCK_ENABLE to send(),
            ROUTE_AUTO_UPDATE to send(),
            ROUTE_AUTO_UPDATE_LAST to skip(TIME),
            // dns
            REMOTE_DNS to mask(SnapshotMask.DNS, DnsServerHistory.REMOTE_PRESETS),
            REMOTE_DNS_DISABLE_IPV6 to send(),
            DIRECT_DNS to mask(SnapshotMask.DNS, DnsServerHistory.DIRECT_PRESETS),
            DIRECT_DNS_DISABLE_IPV6 to send(),
            REMOTE_DNS_HISTORY to skip("servers typed before, not in effect"),
            DIRECT_DNS_HISTORY to skip("servers typed before, not in effect"),
            CORE_BOX_UNDERLYING_DNS to mask(SnapshotMask.DNS, DnsServerHistory.DIRECT_PRESETS),
            DNS_FINAL_OUT to send(),
            ENABLE_DNS_ROUTING to send(),
            FAKEDNS to send(),
            FAKEIP_DISABLE_IPV6 to send(),
            DNS_USE_HOSTS to send(),
            DNS_PREDEFINED_ENABLE to send(),
            DNS_PREDEFINED_RULES to mask(SnapshotMask.LIST),
            DNS_CACHE_CAPACITY to send(),
            DNS_QUERY_TIMEOUT to send(),
            DNS_OPTIMISTIC to send(),
            DNS_OPTIMISTIC_TIMEOUT to send(),
            DNS_DISABLE_CACHE to send(),
            DNS_DISABLE_EXPIRE to send(),
            DNS_PERSIST_CACHE to send(),
            DNS_REVERSE_MAPPING to send(),
            USE_DNS_OBJECT to send(),
            DNS_OBJECT to mask(SnapshotMask.JSON),
            // presets
            MUX_PROTOCOL to send(),
            MUX_MODE to send(),
            MUX_CONCURRENCY to send(),
            MUX_MAX_CONNECTIONS to send(),
            MUX_MIN_STREAMS to send(),
            MUX_PADDING to send(),
            MUX_BRUTAL to send(),
            MUX_BRUTAL_UP_MBPS to send(),
            MUX_BRUTAL_DOWN_MBPS to send(),
            MUX_DEFAULT_ON to send(),
            XRAY_MUX_CONCURRENCY to send(),
            XRAY_MUX_MAX_CONNECTIONS to send(),
            XRAY_MUX_XUDP_CONCURRENCY to send(),
            XRAY_MUX_XUDP_PROXY_UDP443 to send(),
            XRAY_MUX_DEFAULT_ON to send(),
            FRAGMENT_DEFAULT_ON to send(),
            FRAGMENT_IMPLEMENTATION to send(),
            FRAGMENT_SIZE to send(),
            FRAGMENT_SLEEP to send(),
            TLS_TRICKS_DEFAULT_ON to send(),
            UTLS_FINGERPRINT to send(),
            TLS_SPOOF to mask(SnapshotMask.TEXT),
            TLS_SPOOF_METHOD to send(),
            TLS_SPOOF_DEFAULT_ON to send(),
            H2_IDLE_TIMEOUT to send(),
            H2_KEEP_ALIVE_PERIOD to send(),
            H2_STREAM_RECEIVE_WINDOW to send(),
            H2_CONNECTION_RECEIVE_WINDOW to send(),
            H2_MAX_CONCURRENT_STREAMS to send(),
            QUIC_INITIAL_PACKET_SIZE to send(),
            QUIC_DISABLE_PATH_MTU_DISCOVERY to send(),
            // testing
            TEST_URL to mask(SnapshotMask.ADDRESS),
            URL_TEST_TIMEOUT_MS to send(),
            TEST_CONCURRENT to send(),
            DIRECT_TEST_URL to mask(SnapshotMask.ADDRESS),
            SERVICE_CHECK_DISABLED to send(),
            EXIT_COUNTRY_LOOKUP to send(),
            EXIT_LOOKUP_PROVIDER to send(),
            SPEED_TEST_MODE to send(),
            SPEED_TEST_TIMEOUT_MS to send(),
            SIMPLE_DL_URL to mask(SnapshotMask.ADDRESS),
            // subscriptions
            USER_AGENT2 to mask(SnapshotMask.TEXT),
            NET_USE_PROXY to send(),
            NET_INSECURE to send(),
            SUB_AUTO_UPDATE to send(),
            SUB_AUTO_UPDATE_LAST to skip(TIME),
            SUB_CLEAR to send(),
            SUB_SHOW_CHANGE_POPUP to send(),
            SUB_SEND_HWID to send(),
            SUB_CUSTOM_HWID_PARAMS to mask(SnapshotMask.SECRET),
            ALLOW_STOPPING_ACTIVE_PROFILE to send(),
            SUB_TLS_VERSION to send(),
            SUB_HTTP_VERSION to send(),
            SUB_RESPECT_SERVER_INTERVAL to send(),
            // exit
            EXIT_THROUGH to send(),
            // warp: the account's keys, addresses and endpoints identify it
            WARP_MODE to send(),
            WARP_EP to mask(SnapshotMask.ADDRESS),
            WARP_PRIVATE_KEY to mask(SnapshotMask.SECRET),
            WARP_PUBLIC_KEY to mask(SnapshotMask.SECRET),
            WARP_IFC_ADDRS to mask(SnapshotMask.LIST),
            WARP_RESERVED to mask(SnapshotMask.SECRET),
            WARP_AMNEZIA_PACKETS to mask(SnapshotMask.LIST),
            WARP_TOS_ACCEPTED to send(),
            WARP_MASQUE_EP to mask(SnapshotMask.ADDRESS),
            WARP_MASQUE_PRIVATE_KEY to mask(SnapshotMask.SECRET),
            WARP_MASQUE_PEER_PUBLIC_KEY to mask(SnapshotMask.SECRET),
            WARP_MASQUE_IFC_ADDRS to mask(SnapshotMask.LIST),
            WARP_MASQUE_SNI to mask(SnapshotMask.ADDRESS),
            WARP_MASQUE_HTTP_MODE to send(),
            WARP_API_HOSTS to mask(SnapshotMask.LIST),
            WARP_API_TLS_FRAGMENT to send(),
            WARP_API_TLS_RECORD_FRAGMENT to send(),
            WARP_API_TLS_FRAGMENT_FALLBACK_DELAY to send(),
            WARP_FINDER_NODE_FILTER to mask(SnapshotMask.TEXT),
            // core
            LOG_LEVEL to send(),
            XRAY_LOG_LEVEL to send(),
            ENABLE_STATS to send(),
            TRAFFIC_GRAPH_HIDDEN to skip(VIEW),
            TRAFFIC_GRAPH_HIDDEN_DIRS to skip(VIEW),
            TRAFFIC_GRAPH_SECONDS to skip(VIEW),
            TRAFFIC_GRAPH_SMOOTH to skip(VIEW),
            CORE_BOX_CLASH_API to send(),
            CORE_BOX_CLASH_LISTEN_ADDR to mask(SnapshotMask.ADDRESS, LOCAL_ADDRESSES),
            CORE_BOX_CLASH_API_SECRET to mask(SnapshotMask.SECRET),
            CORE_BOX_API_PORT to send(),
            CORE_BOX_API_SECRET to mask(SnapshotMask.SECRET),
            CORE_DNS_IN_PORT to send(),
            XRAY_VLESS_PREFERENCE to send(),
            XRAY_GEOIP_URL to mask(SnapshotMask.ADDRESS),
            XRAY_GEOSITE_URL to mask(SnapshotMask.ADDRESS),
            SKIP_CERT to send(),
            USE_MOZILLA_CERTS to send(),
            XRAY_USE_SYSTEM_CA to send(),
            ENABLE_NTP to send(),
            NTP_SERVER_ADDRESS to mask(SnapshotMask.ADDRESS),
            NTP_SERVER_PORT to send(),
            NTP_INTERVAL to send(),
            NTP_OUTBOUND to send(),
        ).mapKeysTo(LinkedHashMap()) { it.key.key }
    }

    /** Every constant of [Key]: its value is the key (or, for a few, not a settings key at all). */
    @JvmField
    val KEYS: Map<String, SnapshotRule> = linkedMapOf(
        Key.DB_PROFILE to skip("the database file name, not a key"),
        Key.APP_THEME to send(SnapshotType.INT, 0),
        Key.USE_SYSTEM_THEME to send(SnapshotType.BOOL, null),
        Key.NIGHT_THEME to send(SnapshotType.INT_TEXT, 0),
        Key.AMOLED_THEME to send(SnapshotType.BOOL, false),
        Key.APP_LANGUAGE to send(SnapshotType.STRING, ""),
        Key.SERVICE_MODE to send(SnapshotType.STRING, Key.MODE_VPN),
        Key.MODE_VPN to skip("a value of serviceMode, not a key"),
        Key.MODE_PROXY to skip("a value of serviceMode, not a key"),
        Key.PROXY_APPS to send(SnapshotType.BOOL, false),
        Key.BYPASS_MODE to send(SnapshotType.BOOL, true),
        Key.INDIVIDUAL to skip("the package list goes in `split_tunnel`"),
        Key.METERED_NETWORK to send(SnapshotType.BOOL, false),
        Key.ALLOW_BYPASS to send(SnapshotType.BOOL, false),
        Key.SHOW_DIRECT_SPEED to send(SnapshotType.BOOL, true),
        Key.SHOW_GROUP_IN_NOTIFICATION to send(SnapshotType.BOOL, false),
        Key.NOTIFICATION_ACTIONS to send(SnapshotType.LIST, null),
        Key.APPEND_HTTP_PROXY to send(SnapshotType.BOOL, false),
        Key.HTTP_PROXY_BYPASS to mask(SnapshotMask.TEXT, SnapshotType.STRING, ""),
        Key.NETWORK_CHANGE_RESET_CONNECTIONS to send(SnapshotType.BOOL, true),
        Key.WAKE_RESET_CONNECTIONS to send(SnapshotType.BOOL, true),
        Key.LOG_BUF_SIZE to send(SnapshotType.INT, 0),
        Key.ALWAYS_SHOW_ADDRESS to send(SnapshotType.BOOL, false),
        Key.HIDE_FROM_RECENT_APPS to send(SnapshotType.BOOL, false),
        Key.PREVIEW_HINT_DISMISSED_VERSION to skip(STATE),
        Key.GROUP_LAYOUT_MODE to send(SnapshotType.INT_TEXT, 0),
        Key.COMPACT_PROFILE_ROWS to send(SnapshotType.BOOL, false),
        Key.COMPACT_GROUP_CARDS to send(SnapshotType.BOOL, false),
        Key.PROFILE_DIRTY to skip("profile editor cache"),
        Key.PROFILE_ID to skip("the selected server goes in `selected_server`"),
        Key.PROFILE_GROUP to skip("profile editor cache"),
        Key.PROFILE_CURRENT to skip(STATE),
        Key.RUNNING_PROFILES to skip(STATE),
        Key.RUNNING_ROUTE to skip(STATE),
        Key.RUNNING_SERVICES to skip(STATE),
        Key.SERVER_CONFIG to skip("profile editor cache"),
        Key.GROUP_NAME to skip("group editor cache"),
        Key.GROUP_TYPE to skip("group editor cache"),
        Key.SUBSCRIPTION_LINK to skip("group editor cache"),
        Key.APP_TLS_VERSION to send(SnapshotType.STRING, ""),
        Key.UPDATE_CHECK_AUTO to send(SnapshotType.BOOL, true),
        Key.UPDATE_WIFI to send(SnapshotType.BOOL, true),
        Key.UPDATE_SKIPPED_VERSION_CODE to skip(STATE),
        Key.RESUME_AFTER_UPDATE to skip(STATE),
        Key.BATTERY_PROMPT_SHOWN to skip(STATE),
        Key.LOG_EXPORT_REDACT to send(SnapshotType.BOOL, true),
        Key.LOG_FONT_SIZE to skip(VIEW),
        Key.HWID_FALLBACK to skip("an HWID; the pairs carry the effective one"),
        Key.WIFI_PERMISSION_ASKED to skip(STATE),
        Key.SERVICE_ERROR to skip("an error text, may hold addresses"),
        Key.SERVICE_ERROR_DNS to skip(STATE),
        Key.SERVICE_ERROR_GEO to skip(STATE),
        Key.SERVICE_ERROR_RULE_SETS to skip(STATE),
        Key.START_WITHOUT_RULE_SETS to skip(STATE),
        // The WebDAV host is the user's own account (often named after them): only whether it is set.
        Key.WEBDAV_SERVER to mask(SnapshotMask.TEXT, SnapshotType.STRING, ""),
        Key.WEBDAV_USERNAME to mask(SnapshotMask.SECRET, SnapshotType.STRING, ""),
        Key.WEBDAV_PASSWORD to mask(SnapshotMask.SECRET, SnapshotType.STRING, ""),
        Key.WEBDAV_PATH to mask(SnapshotMask.TEXT, SnapshotType.STRING, "Throne"),
        Key.DEVICE_ID to skip("a device identifier"),
        Key.DEVICE_NAME to mask(SnapshotMask.TEXT, SnapshotType.STRING, ""),
    )

    /** Keys Crown code keeps in the settings table. */
    @JvmField
    val CROWN: Map<String, SnapshotRule> = linkedMapOf(
        ServiceRestore.KEY_WANTED to skip(STATE),
        ServiceRestore.KEY_RESTORES to skip(STATE),
        ServiceRestore.KEY_UNCONNECTED to skip(STATE),
        ExternalControl.KEY_ALLOWED to send(SnapshotType.BOOL, false),
        // Whether «Авто» learns. What it learned is in a file of its own and never sent.
        AutoMemory.KEY_LEARNING to send(SnapshotType.BOOL, true),
        SimpleHooks.KEY_CONNECTED_SINCE to skip(TIME),
        SimpleHooks.KEY_SERVICE_STARTS to skip(STATE),
        OwnerGuard.KEY_NAMES_DNS_OWNERS to skip(STATE),
        TrafficModes.KEY_MODE to send(SnapshotType.STRING, null),
        TrafficModes.KEY_MODE_REV to skip(STATE),
        TrafficModes.KEY_APPS_SELECTED to skip("packages of a mode not in effect; the effective list is in `split_tunnel`"),
        TrafficModes.KEY_APPS_BYPASS to skip("packages of a mode not in effect; the effective list is in `split_tunnel`"),
        TrafficModes.KEY_MODE_FALLBACK to skip(STATE),
        TrafficModes.KEY_MANAGED_SMART_ROUTE to skip("an id"),
        TrafficModes.KEY_MANAGED_WHITELIST_ROUTE to skip("an id"),
        TrafficModes.KEY_MANAGED_AUTO to skip("an id"),
        TrafficModes.KEY_MANAGED_AUTO_WHITELIST to skip("an id"),
        TrafficModes.KEY_MANAGED_COUNTRY to skip("an id"),
        // TrafficModes.ensureSelector: <managed key> + "_tuning", the tuning version of each managed auto-selector.
        TrafficModes.KEY_MANAGED_AUTO + "_tuning" to skip(STATE),
        TrafficModes.KEY_MANAGED_AUTO_WHITELIST + "_tuning" to skip(STATE),
        TrafficModes.KEY_MANAGED_COUNTRY + "_tuning" to skip(STATE),
        TrafficModes.KEY_COUNTRY_CHOICE to send(SnapshotType.STRING, null),
        RegimeStore.KEY_REGIME to skip("the network regime, sent by `regime_change`"),
        RegimeStore.KEY_NETWORK_SINCE to skip(STATE),
        RegimeStore.KEY_RECENT to skip("results of recent networks, the one in effect is sent by `regime_change`"),
        RegimeStore.KEY_WHITELIST_RULES to skip("the network regime in effect, sent by `regime_change`"),
        AutoRecheck.KEY_LAST_AT to skip(TIME),
        // Upstream's restore writes it (BackupRestore's private REMEMBER_ID): the selected profile of a backup.
        "remember_id" to skip("an id"),
        SubscriptionTelemetry.KEY_REPAIR_REFRESH to skip(TIME),
    )

    /** Per-service routing choices and per-group subscription state. */
    @JvmField
    val CROWN_PREFIXES: Map<String, SnapshotRule> = linkedMapOf(
        "simple_service_geosite-" to skip(STATE),
        "simple_sub_mark_" to skip(STATE),
        "simple_sub_later_" to skip(STATE),
        "simple_sub_hidden_" to skip(STATE),
        "simple_sub_alert_" to skip(STATE),
    )

    /**
     * The `remote` mark (design D7, spec «Закрытый список `remote`», add-proactive-telemetry C7): the stored keys a remote
     * change may write, with the name of the change setting that writes each. Nothing else is in reach of a change. The
     * mode applier then derives the per-app keys of the core from the mode, as for a choice on the screen.
     */
    val REMOTE: Map<String, String> = linkedMapOf(
        TrafficModes.KEY_MODE to "traffic_mode",
        TrafficModes.KEY_MODE_REV to "traffic_mode",
        TrafficModes.KEY_MODE_FALLBACK to "traffic_mode",
        TrafficModes.KEY_APPS_SELECTED to "split_tunnel",
        TrafficModes.KEY_APPS_BYPASS to "split_tunnel",
        SettingsRegistry.REMOTE_DNS.key to "remote_dns",
        SettingsRegistry.DIRECT_DNS.key to "direct_dns",
        SettingsRegistry.VPN_MTU.key to "mtu",
        SettingsRegistry.VPN_IPV6.key to "vpn_ipv6",
        SettingsRegistry.SUB_AUTO_UPDATE.key to "sub_auto_update",
    )

    /** The rule of [key], or null when it has none (then it is counted in `unlabeled`). */
    @JvmStatic
    fun ruleOf(key: String): SnapshotRule? = REGISTRY[key] ?: KEYS[key] ?: CROWN[key]
        ?: CROWN_PREFIXES.entries.firstOrNull { key.startsWith(it.key) }?.value
}
