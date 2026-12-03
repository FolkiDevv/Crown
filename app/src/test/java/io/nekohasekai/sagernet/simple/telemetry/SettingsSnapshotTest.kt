package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Снимок настроек lets no secret, address or own text through (add-proactive-telemetry C5, task 11.3; spec
 * «Снимок настроек»). The values are recognisable on purpose: each test searches the whole snapshot JSON for them.
 */
class SettingsSnapshotTest {

    private val domains = listOf("sub.crown.test")

    private class StoredGroup(val url: String, val options: String)

    private val ownGroup = StoredGroup(
        "https://sub.crown.test/api/sub/OwnShortUuid42",
        """{"hwid":"OWN-HWID-777","hwid_model":"Pixel-HWID-MODEL","user_agent":"OwnAgentText/9","name_filter":"NL"}""",
    )
    private val foreignGroup = StoredGroup(
        "https://foreign-panel.example.net/sub/ForeignToken9876?key=ForeignLinkKey",
        """{"user_agent":"ForeignAgent/1","name_filter":"ForeignFilterText"}""",
    )

    private fun groups(items: List<StoredGroup> = listOf(ownGroup, foreignGroup)) =
        SettingsSnapshot.ownGroups(items, domains, { it.url }) { item, sub ->
            SettingsSnapshot.Group(sub, false, false, false, false, false, false, false, item.options)
        }

    /** A profile with rules full of addresses: only counts and built-in rule-set names may leave. */
    private fun route(name: String) = RouteProfile().apply {
        id = 5
        this.name = name
        rules = mutableListOf(
            RouteRule().apply {
                domain_suffix = mutableListOf("private-intranet.example.com")
                ip_cidr = mutableListOf("203.0.113.0/24")
                outbound_id = OutboundIds.DIRECT
            },
            RouteRule().apply {
                rule_set = mutableListOf("geosite-ru", "https://rules.private.example/secret-list.srs")
                outbound_id = OutboundIds.PROXY
            },
            RouteRule().apply {
                package_name = mutableListOf("com.private.bankapp")
                action = "reject"
            },
        )
    }

    private fun input(
        rows: Map<String, String> = emptyMap(),
        route: RouteProfile? = null,
        source: String? = null,
        selected: SettingsSnapshot.Selected? = null,
    ) = SettingsSnapshot.Input(
        rows = rows,
        groups = groups(),
        route = route,
        routeSource = source,
        builtinRuleSet = { it == "geosite-ru" },
        selected = selected,
        advanced = true,
    )

    private fun build(input: SettingsSnapshot.Input): SettingsSnapshot.Built = SettingsSnapshot.build(input)!!

    private fun assertAbsent(json: String, vararg traces: String) {
        for (trace in traces) assertFalse("'$trace' leaked into the snapshot: $json", json.contains(trace, ignoreCase = true))
    }

    @Test
    fun theWebDavPasswordIsOnlySet() {
        val built = build(input(mapOf(
            Key.WEBDAV_PASSWORD to "Hunter2-WebDAV-Secret",
            Key.WEBDAV_USERNAME to "alice.private.user",
            Key.WEBDAV_SERVER to "https://alice:DavUrlPass@dav.private-host.example:8443/remote.php/dav/files",
        )))
        val settings = built.content.getJSONObject("settings")
        // Spec scenario «Задан пароль WebDAV»: {"set": true}, no length, no hash.
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(settings.getJSONObject(Key.WEBDAV_PASSWORD)))
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(settings.getJSONObject(Key.WEBDAV_USERNAME)))
        // The WebDAV host is the user's own account: only whether it is set.
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(settings.getJSONObject(Key.WEBDAV_SERVER)))
        assertAbsent(built.canonical, "Hunter2", "WebDAV-Secret", "alice", "DavUrlPass", "8443", "remote.php", "files",
            "private-host")
    }

    @Test
    fun aCommaInsideAUrlNeverCutsIt() {
        val built = build(input(mapOf(
            SettingsRegistry.REMOTE_DNS.key to "https://dns.example.org/dns-query?a=1,secret_token",
            SettingsRegistry.DIRECT_DNS.key to "https://dnsuser:p,ass@dns2.example.org/q",
            SettingsRegistry.TEST_URL.key to "https://probe.example.com/files/alice,secret_folder",
        )))
        val settings = built.content.getJSONObject("settings")
        assertEquals("""{"host":"dns.example.org","scheme":"https"}""",
            SettingsSnapshot.canonical(settings.get(SettingsRegistry.REMOTE_DNS.key)))
        // User info anywhere: only set.
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(settings.get(SettingsRegistry.DIRECT_DNS.key)))
        assertEquals("""{"host":"probe.example.com","scheme":"https"}""",
            SettingsSnapshot.canonical(settings.get(SettingsRegistry.TEST_URL.key)))
        assertAbsent(built.canonical, "secret_token", "dnsuser", "ass@", "secret_folder", "alice")
    }

    /** Scheme and host only for an unambiguous address: no '@' (nor %40), no whitespace, a plain DNS name or IP literal. */
    @Test
    fun anAddressWithAnyAtOrAnOddHostIsOnlySet() {
        fun parts(text: String) = SettingsSnapshot.addressParts(text)
        // The after-check's leak: a password of digits and '/' read by a URL parser as host:port/path.
        assertNull(parts("https://Zq7alice:1234/Zq7a/Zq7b@dns-secret.example.test/q"))
        assertNull(parts("https://Zq7alice:/Zq7a/Zq7b@dns-secret.example.test/q"))
        // A user name alone, with or without a slash-laden token.
        assertNull(parts("alice@dns.example"))
        assertNull(parts("https://tok/en/x@dns.example"))
        // '@' in the path, the query, the fragment: the whole value is only set.
        assertNull(parts("https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat"))
        assertNull(parts("https://dns.example/q?u=a@b"))
        assertNull(parts("https://dns.example/q#a@b"))
        // Percent-encoded '@' (%40) counts as '@'; other percent-encoding in a path is fine.
        assertNull(parts("https://al%40ice:pw.dns.example/q"))
        assertNull(parts("https://dns.example/q%40x"))
        assertEquals("https" to "dns.example", parts("https://dns.example/a%20b"))
        // Whitespace or control characters inside.
        assertNull(parts("https://al ice:pw/dns.example"))
        assertNull(parts("https://dns.example/q\tx"))
        // Hosts: IPv6 literal (bracketed or bare) yes, with a zone id no; a trailing dot dropped; IDN (non-ASCII) no.
        assertEquals("tls" to "2001:db8::1", parts("tls://[2001:db8::1]:853"))
        assertEquals(null to "2001:db8::1", parts("2001:db8::1"))
        assertNull(parts("https://[fe80::1%25wlan0]/q"))
        assertNull(parts("fe80::1%wlan0"))
        assertEquals("https" to "dns.example", parts("https://dns.example./dns-query"))
        assertNull(parts("https://пример.рф/dns-query"))
        assertNull(parts("https://\u212Aey.example/dns-query"))
        assertEquals("https" to "xn--e1afmkfd.xn--p1ai", parts("https://xn--e1afmkfd.xn--p1ai/dns-query"))
        // Earlier forms.
        assertNull(parts("socks5://alice:pa#ss@192.0.2.4:1080"))
        assertNull(parts("https://bob:p/w@dns.example/dns-query"))
        assertNull(parts("https://tok?en@dns.example"))
        assertNull(parts("https://alice:pa"))
        assertNull(parts("https://[2001:db8::1]x"))
        assertNull(parts("https://u:p@[2001:db8::1]:8443/q"))
        assertNull(parts("https://user:p@ss/x@dns.example/dns-query"))
        assertNull(parts("https://me@mail.com:1234/abc@dns.example"))
        assertNull(parts("dns_under.example"))
        assertEquals("https" to "dns.example", parts("https://dns.example:8443/dns-query?x=1#f"))
        val built = build(input(mapOf(SettingsRegistry.REMOTE_DNS.key to "https://carol:se#cret@dns.example.org/dns-query")))
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(built.content.getJSONObject("settings").get(SettingsRegistry.REMOTE_DNS.key)))
        assertAbsent(built.canonical, "carol", "se#cret")
    }

    @Test
    fun dnsListsSplitLikeTheCore() {
        fun dns(text: String) = SettingsSnapshot.canonical(SettingsSnapshot.address(text, list = true))
        assertEquals("""[{"host":"dns.google"},{"host":"one.one.one.one"}]""", dns("dns.google, one.one.one.one"))
        assertEquals("""[{"host":"1.1.1.1"},{"host":"8.8.8.8"}]""", dns("1.1.1.1:53, 8.8.8.8:53"))
        assertEquals("""[{"host":"1.1.1.1","scheme":"tls"},{"host":"8.8.8.8"}]""", dns("tls://1.1.1.1, 8.8.8.8:53"))
        assertEquals("""[{"host":"1.1.1.1"},{"host":"local"}]""", dns("1.1.1.1, local"))
        // A number after a URL path is part of it, not a host.
        assertEquals("""{"host":"dns.example","scheme":"https"}""", dns("https://dns.example/q/1,42"))
        assertEquals("""[{"host":"1.1.1.1"},{"host":"2606:4700:4700::1111"}]""", dns("1.1.1.1, 2606:4700:4700::1111"))
        // Commas inside user info never let a piece of it start a server.
        assertEquals("""{"set":true}""", dns("https://user:pa,ss,wo,rd@dns.example"))
        assertEquals("""{"set":true}""", dns("https://user:12,34,56@dns.example"))
        assertEquals("""{"set":true}""", dns("https://u,s,er:pw@dns.example"))
    }

    @Test
    fun aLongDefaultGoesWhole() {
        val settings = build(input()).content.getJSONObject("settings")
        assertEquals(SettingsRegistry.XRAY_GEOIP_URL.default, settings.getString(SettingsRegistry.XRAY_GEOIP_URL.key))
        assertTrue(SettingsRegistry.XRAY_GEOIP_URL.default.length > SettingsSnapshot.MAX_TEXT)
    }

    @Test
    fun textWithColonsIsNotAHost() {
        assertNull(SettingsSnapshot.addressParts("socks:user:pass"))
        assertNull(SettingsSnapshot.addressParts("urn:secret:token"))
        assertNull(SettingsSnapshot.addressParts("host.example:8443:extra"))
        assertEquals(null to "2001:db8::1", SettingsSnapshot.addressParts("2001:db8::1"))
        assertEquals(null to "1.1.1.1", SettingsSnapshot.addressParts("1.1.1.1:53"))
    }

    @Test
    fun longSentTextIsOnlySetAndRouteActionsAreKnown() {
        val smuggled = "SmuggledText" + "x".repeat(200)
        val built = build(input(
            mapOf(
                SettingsRegistry.UTLS_FINGERPRINT.key to smuggled,
                SettingsRegistry.SERVICE_CHECK_DISABLED.key to org.json.JSONArray((1..500).map { "id$it" }).toString(),
            ),
            route = RouteProfile().apply {
                rules = MutableList(300) { i -> RouteRule().apply { action = "CraftedAction$i" } }
            },
            source = "user",
        ))
        val settings = built.content.getJSONObject("settings")
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(settings.get(SettingsRegistry.UTLS_FINGERPRINT.key)))
        assertEquals(SettingsSnapshot.MAX_LIST, settings.getJSONArray(SettingsRegistry.SERVICE_CHECK_DISABLED.key).length())
        assertEquals("""{"other":300}""", SettingsSnapshot.canonical(built.content.getJSONObject("route").get("actions")))
        assertAbsent(built.canonical, "SmuggledText", "CraftedAction")
    }

    @Test
    fun groupOptionsKeepOnlySwitchesAndNormalizedValues() {
        val group = SettingsSnapshot.ownGroups(listOf(ownGroup), domains, { it.url }) { _, sub ->
            SettingsSnapshot.Group(sub, false, false, false, false, false, false, false,
                """{"name_filter":"MyPrivateFilter","name_exclude":"Other","country_filter":"NL,!RU","type_exclude":["vless","Bad Id!"],"url_test":true,"update_interval":60}""")
        }
        val options = build(SettingsSnapshot.Input(emptyMap(), group, null, null, { false }, null, null))
            .content.getJSONArray("groups").getJSONObject(0).getJSONObject("options")
        assertEquals("""{"country_filter":"NL,!RU","name_exclude":{"set":true},"name_filter":{"set":true},""" +
            """"type_exclude":["vless"],"update_interval":60,"url_test":true}""", SettingsSnapshot.canonical(options))
    }

    @Test
    fun anUnsetSecretSaysSo() {
        val settings = build(input()).content.getJSONObject("settings")
        assertEquals("""{"set":false}""", SettingsSnapshot.canonical(settings.getJSONObject(Key.WEBDAV_PASSWORD)))
    }

    @Test
    fun aCustomDnsGivesOnlySchemeAndHost() {
        val built = build(input(mapOf(
            SettingsRegistry.REMOTE_DNS.key to "https://dns.example.org:8443/dns-query?x=1",
            SettingsRegistry.DIRECT_DNS.key to "tls://198.51.100.53:853, udp://[2001:db8::53]:5353",
        )))
        val settings = built.content.getJSONObject("settings")
        // Spec scenario «Свой удалённый DNS с путём».
        assertEquals("""{"host":"dns.example.org","scheme":"https"}""",
            SettingsSnapshot.canonical(settings.get(SettingsRegistry.REMOTE_DNS.key)))
        assertEquals("""[{"host":"198.51.100.53","scheme":"tls"},{"host":"2001:db8::53","scheme":"udp"}]""",
            SettingsSnapshot.canonical(settings.get(SettingsRegistry.DIRECT_DNS.key)))
        assertAbsent(built.canonical, "dnsuser", "DnsUrlPassword", "8443", "dns-query", "x=1", "5353", ":853")
    }

    @Test
    fun aDefaultOrPresetAddressGoesAsItIs() {
        val settings = build(input(mapOf(SettingsRegistry.DIRECT_DNS.key to "77.88.8.8"))).content.getJSONObject("settings")
        assertEquals("77.88.8.8", settings.getString(SettingsRegistry.DIRECT_DNS.key))
        assertEquals(SettingsRegistry.REMOTE_DNS.default, settings.getString(SettingsRegistry.REMOTE_DNS.key))
    }

    @Test
    fun theUsersOwnJsonGivesOnlyItsTopLevelKeys() {
        val built = build(input(mapOf(
            SettingsRegistry.DNS_OBJECT.key to
                """{"servers":[{"type":"https","server":"203.0.113.77","path":"/OwnDnsPath"}],"final":"own-dns-tag"}""",
            SettingsRegistry.CUSTOM_INBOUND.key to
                """{"inbounds":[{"type":"socks","listen":"198.51.100.9","users":[{"username":"InUser","password":"InboundPass"}]}]}""",
            SettingsRegistry.INBOUND_PASS.key to "MixedInboundPassword",
        )))
        val settings = built.content.getJSONObject("settings")
        assertEquals("""{"keys":["final","servers"],"set":true}""",
            SettingsSnapshot.canonical(settings.getJSONObject(SettingsRegistry.DNS_OBJECT.key)))
        assertEquals("""{"keys":["inbounds"],"set":true}""",
            SettingsSnapshot.canonical(settings.getJSONObject(SettingsRegistry.CUSTOM_INBOUND.key)))
        assertAbsent(built.canonical, "203.0.113.77", "OwnDnsPath", "own-dns-tag", "198.51.100.9", "InUser", "InboundPass",
            "MixedInboundPassword")
    }

    @Test
    fun brokenOwnJsonIsOnlySet() {
        val shown = SettingsSnapshot.ownJson("{not json 203.0.113.5")
        assertEquals("""{"set":true,"valid":false}""", SettingsSnapshot.canonical(shown))
    }

    @Test
    fun theWarpAccountAndOtherSecretsAreOnlySet() {
        val built = build(input(mapOf(
            SettingsRegistry.WARP_PRIVATE_KEY.key to "WarpPrivateKeyBase64==",
            SettingsRegistry.WARP_EP.key to "162.159.192.77:2408",
            SettingsRegistry.WARP_IFC_ADDRS.key to """["172.16.0.2/32","2606:4700:110:8a1e::1/128"]""",
            SettingsRegistry.CORE_BOX_API_SECRET.key to "ApiSecretValue0",
            SettingsRegistry.SUB_CUSTOM_HWID_PARAMS.key to "hwid=CustomHwidValue",
            SettingsRegistry.USER_AGENT2.key to "MyOwnUserAgentText",
            SettingsRegistry.VPN_PRIVATE_RANGES.key to """["192.168.77.0/24"]""",
        )))
        assertAbsent(built.canonical, "WarpPrivateKeyBase64", "2408", "172.16.0.2", "2606:4700", "ApiSecretValue0",
            "CustomHwidValue", "MyOwnUserAgentText", "192.168.77")
        val settings = built.content.getJSONObject("settings")
        assertEquals("""{"count":2,"set":true}""", SettingsSnapshot.canonical(settings.get(SettingsRegistry.WARP_IFC_ADDRS.key)))
    }

    @Test
    fun aForeignGroupAndItsServersAreNotThere() {
        val built = build(input(selected = SettingsSnapshot.Selected.Foreign, route = route("Foreign Route Name"), source = "foreign"))
        val groups = built.content.getJSONArray("groups")
        assertEquals(1, groups.length())
        val own = groups.getJSONObject(0)
        assertEquals(OwnSubscriptions.subHash("OwnShortUuid42"), own.getString("sub"))
        // No hwid* fields, the user agent only set.
        assertFalse(own.getJSONObject("options").has("hwid"))
        assertFalse(own.getJSONObject("options").has("hwid_model"))
        assertEquals("""{"set":true}""", SettingsSnapshot.canonical(own.getJSONObject("options").get("user_agent")))
        assertEquals("""{"foreign":true}""", SettingsSnapshot.canonical(built.content.get("selected_server")))
        assertAbsent(built.canonical, "foreign-panel", "ForeignToken9876", "ForeignLinkKey", "ForeignAgent", "ForeignFilterText",
            "Foreign Route Name", "OwnShortUuid42", "OWN-HWID-777", "Pixel-HWID-MODEL", "OwnAgentText", "sub.crown.test")
    }

    @Test
    fun theRouteGivesOnlyCountsAndBuiltInRuleSets() {
        val built = build(input(route = route("User Private Route"), source = "user"))
        val route = built.content.getJSONObject("route")
        assertEquals("user", route.getString("source"))
        assertEquals(3, route.getInt("rules"))
        assertEquals("""["geosite-ru"]""", route.getJSONArray("rule_sets").toString())
        assertEquals(1, route.getInt("rule_sets_other"))
        assertEquals(1, route.getJSONObject("matchers").getInt("ip_cidr"))
        assertEquals(1, route.getJSONObject("actions").getInt("reject"))
        assertFalse(route.has("name"))
        assertAbsent(built.canonical, "private-intranet", "203.0.113", "rules.private.example", "secret-list",
            "com.private.bankapp", "User Private Route")
    }

    @Test
    fun anOwnServerIsNamed() {
        val built = build(input(selected = SettingsSnapshot.Selected.Own("Нидерланды 1")))
        assertEquals("Нидерланды 1", built.content.getJSONObject("selected_server").getString("name"))
        assertEquals("own", built.content.getString("selected_kind"))
    }

    @Test
    fun splitTunnelListsPackagesWithoutNames() {
        val built = build(input(mapOf(
            Key.PROXY_APPS to "true",
            Key.BYPASS_MODE to "false",
            Key.INDIVIDUAL to "org.telegram.messenger\ncom.android.chrome\nnot a package!\norg.telegram.messenger",
        )))
        val split = built.content.getJSONObject("split_tunnel")
        assertEquals("""{"bypass":false,"packages":["com.android.chrome","org.telegram.messenger"],"packages_total":2,"proxy_apps":true}""",
            SettingsSnapshot.canonical(split))
        assertFalse(built.content.getJSONObject("settings").has(Key.INDIVIDUAL))
    }

    @Test
    fun aLongAppListIsCut() {
        val apps = (1..3000).joinToString("\n") { "com.example.app$it" }
        val split = build(input(mapOf(Key.INDIVIDUAL to apps))).content.getJSONObject("split_tunnel")
        assertEquals(3000, split.getInt("packages_total"))
        assertEquals(SettingsSnapshot.MAX_PACKAGES, split.getJSONArray("packages").length())
    }

    @Test
    fun aHugeAppListStaysUnderTheEventLimit() {
        // 512 packages of 250 characters would be 128 KiB: the list goes, its count stays.
        val apps = (1..3000).joinToString("\n") { "com.example." + "x".repeat(230) + ".n$it" }
        val built = build(input(mapOf(Key.PROXY_APPS to "true", Key.INDIVIDUAL to apps)))
        assertTrue(built.canonical.toByteArray().size <= SettingsSnapshot.MAX_CONTENT_BYTES)
        val split = built.content.getJSONObject("split_tunnel")
        assertEquals(3000, split.getInt("packages_total"))
        assertEquals(0, split.getJSONArray("packages").length())
        assertTrue(built.content.getBoolean("truncated"))
        // The whole event, envelope included, stays under the queue's 64 KiB.
        val event = TelemetryEvent("0".repeat(32), "settings_snapshot", "ui", 1L, 1L, 1, 1L, built.fields())
        assertTrue(event.queued().size <= TelemetryStore.MAX_EVENT_BYTES)
    }

    @Test
    fun aHugeOwnJsonIsBounded() {
        val json = JSONObject()
        for (i in 1..400) json.put("key_$i", "203.0.113.$i")
        // Free text as a key is only counted.
        json.put("198.51.100.7 MyHomeBox", 1).put("Servers", 2)
        val built = build(input(mapOf(SettingsRegistry.DNS_OBJECT.key to json.toString())))
        val shown = built.content.getJSONObject("settings").getJSONObject(SettingsRegistry.DNS_OBJECT.key)
        assertEquals(SettingsSnapshot.MAX_JSON_KEYS, shown.getJSONArray("keys").length())
        assertEquals(2, shown.getInt("keys_other"))
        assertAbsent(built.canonical, "203.0.113", "198.51.100.7", "MyHomeBox")
        // Larger than 64 KiB of text: not even parsed.
        val huge = "{\"servers\":\"" + "x".repeat(SettingsSnapshot.MAX_JSON_CHARS) + "\"}"
        assertEquals("""{"large":true,"set":true}""", SettingsSnapshot.canonical(SettingsSnapshot.ownJson(huge)))
    }

    @Test
    fun unlabelledKeysAreOnlyCounted() {
        val built = build(input(mapOf("future_key_one" to "FutureValue1", "future_key_two" to "x", Key.DEVICE_ID to "device-uuid-1")))
        assertEquals(2, built.content.getInt("unlabeled"))
        assertAbsent(built.canonical, "future_key", "FutureValue1", "device-uuid-1")
    }

    @Test
    fun theHashFollowsTheContentNotTheOrder() {
        val a = build(input(linkedMapOf(Key.APP_LANGUAGE to "ru", SettingsRegistry.VPN_MTU.key to "1500")))
        val b = build(input(linkedMapOf(SettingsRegistry.VPN_MTU.key to "1500", Key.APP_LANGUAGE to "ru")))
        val c = build(input(linkedMapOf(SettingsRegistry.VPN_MTU.key to "1400", Key.APP_LANGUAGE to "ru")))
        assertEquals(a.hash, b.hash)
        assertTrue(a.hash != c.hash)
        assertTrue(Regex("^[0-9a-f]{64}$").matches(a.hash))
        assertEquals(SettingsSnapshot.sha256(a.canonical), a.hash)
        // Timestamps and state do not change the hash.
        val d = build(input(linkedMapOf(SettingsRegistry.VPN_MTU.key to "1500", Key.APP_LANGUAGE to "ru",
            SettingsRegistry.SUB_AUTO_UPDATE_LAST.key to "1800000000", TrafficModes.KEY_MODE_REV to "17")))
        assertEquals(a.hash, d.hash)
    }

    @Test
    fun effectiveValuesAndUi() {
        val built = build(input(mapOf(TrafficModes.KEY_MODE to "smart", Key.SERVICE_MODE to "proxy")))
        val settings = built.content.getJSONObject("settings")
        assertEquals(SettingsRegistry.VPN_MTU.default, settings.getInt(SettingsRegistry.VPN_MTU.key))
        assertTrue(settings.getBoolean(Key.UPDATE_CHECK_AUTO))
        val ui = built.content.getJSONObject("ui")
        assertEquals("smart", ui.getString("traffic_mode"))
        assertEquals("proxy", ui.getString("service_mode"))
        assertEquals("simple", ui.getString("launch"))
        assertTrue(ui.getBoolean("advanced"))
        // The event fields: content plus the hash.
        val fields = built.fields()
        assertEquals(built.hash, fields.getString("hash"))
        assertNotNull(fields.getJSONObject("settings"))
        assertNull(SettingsSnapshot.addressParts("https://"))
    }
}
