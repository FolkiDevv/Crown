package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.simple.repair.ReportRedactor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * No trace of a secret in ANY file of the Пакет журнала (add-proactive-telemetry C8, task 14.3; spec «Пакет журнала»):
 * the bundle is cleaned the way [TelemetryLogs] composes it — [ReportRedactor] from every profile's server names and
 * secret values, every subscription link, the secret settings, the own subscription's servers named — over a log, a
 * report and a config full of made-up, recognisable secrets. Own servers appear by their label only, foreign and manual
 * ones as `<server-N>`, the subscription links as `<subscription-N>`.
 */
class LogBundlePrivacyTest {

    // ---- made-up, recognisable values (none is real)
    private val ownToken = "OWNtokenZZ9QwErTy7731"
    private val ownSub = "https://sub.own-panel-test.example/api/sub/$ownToken"
    private val foreignToken = "FOREIGNtok3nXX55aabbcc"
    private val foreignSub = "https://lists.foreign-subs-test.example/s/$foreignToken?flag=clash"
    private val ownHost = "nl1.own-vpn-test.example"
    private val ownIp = "198.51.100.77"
    private val ownPort = 48443
    private val ownUuid = "c0ffee00-1234-4abc-8def-0123456789ab"
    private val foreignHost = "edge.foreign-vpn-test.example"
    private val foreignPort = 37771
    private val foreignPassword = "ForeignPa55-word!Q"
    private val manualIp = "203.0.113.199"
    private val manualPort = 51888
    private val manualPrivateKey = "mAnUaLpRiVaTeKeY0123456789abcdefABCDEF012="
    private val webdavPassword = "W3bDavS3cret#Pass"
    private val customJsonHost = "custom-json-test.example"
    private val customJsonPassword = "CustomJs0nPassw0rd"
    private val clientIp = "192.0.2.41"
    private val crashUrlHost = "crash-url-host-test.example"
    private val visitedHost = "www.visited-site-test.example"
    private val routedHost = "bank-routed-test.example"

    private val ownProfile = """{"type":"vless","name":"Нидерланды 1","server":"$ownHost","server_port":$ownPort,"uuid":"$ownUuid"}"""
    private val ownIpProfile = """{"type":"trojan","name":"Нидерланды 2","server":"$ownIp","server_port":$ownPort,"password":"$ownUuid"}"""
    private val foreignProfile = """{"type":"shadowsocks","name":"Foreign A","server":"$foreignHost","server_port":$foreignPort,"password":"$foreignPassword"}"""
    private val manualProfile = """{"type":"wireguard","name":"","server":"$manualIp","server_port":$manualPort,"private_key":"$manualPrivateKey"}"""
    private val customPort = 41234
    // As the app stores a Custom profile: its JSON config is a STRING inside the profile JSON (Custom.exportToJson).
    private val customConfig = JSONObject().put("name", "Custom X").put("type", "custom").put("subtype", "outbound")
        .put("config", """{"type":"socks","server":"$customJsonHost","server_port":$customPort,"password":"$customJsonPassword"}""")
        .toString()
    // An own server whose name holds its IP; its SNI is another name of it.
    private val ownSniHost = "cdn-sni-own-test.example"
    private val ownSniProfile = """{"type":"vless","name":"NL $ownIp","server":"$ownIp","server_port":443,"uuid":"$ownUuid","tls":{"server_name":"$ownSniHost"}}"""

    private val secrets = listOf(
        ownToken, ownSub, foreignToken, foreignSub, ownHost, ownIp, ownUuid, foreignHost, foreignPassword, manualIp,
        manualPrivateKey, webdavPassword, customJsonHost, customJsonPassword, clientIp, crashUrlHost, visitedHost,
        "visited-site-test", routedHost, "bank-routed-test",
        "own-panel-test", "foreign-subs-test", "own-vpn-test", "foreign-vpn-test", "$ownPort", "$foreignPort", "$manualPort",
        "$customPort", ownSniHost, "sni-own-test", "198 51 100 77",
        // The names of the other profiles (spec «Свои и чужие серверы»: a foreign server only as {foreign}).
        "Foreign A", "Custom X", "Manual WG",
    )

    /** As [TelemetryLogs] builds it through RepairReportExport.redactor(ownGroups, secretSettings). */
    private fun redactor(): ReportRedactor {
        val profiles = listOf(
            Triple(ownHost, ownProfile, "Нидерланды 1"),
            Triple(ownIp, ownIpProfile, "Нидерланды 2"),
            Triple(foreignHost, foreignProfile, null),
            Triple(manualIp, manualProfile, null),
            // A Custom profile's outbound.server is "" (its server is inside the config string).
            Triple("", customConfig, null),
            Triple(ownIp, ownSniProfile, "NL $ownIp"),
        )
        val servers = LinkedHashSet<String>()
        val values = LinkedHashSet<String>(listOf(webdavPassword))
        val named = LinkedHashMap<String, String>()
        // hideNames: a profile that is not own (or whose name cannot be its label) gives its name to its server's label.
        val others = LinkedHashMap<String, String>()
        val displays = mapOf(foreignProfile to "Foreign A", manualProfile to "Manual WG", customConfig to "Custom X", ownSniProfile to "NL $ownIp")
        for ((server, json, own) in profiles) {
            val names = ReportRedactor.serverNames(server, json)
            servers += names
            values += ReportRedactor.secretValues(json)
            // hidePorts: every port of the profile JSON (443 and 1080 are common and stay).
            ReportRedactor.serverPorts(json).mapNotNull(ReportRedactor::portSecret).forEach { values += it }
            if (own != null && ReportRedactor.namedLabel(own, names) != null) {
                for (n in names) named.putIfAbsent(n, own)
                continue
            }
            val display = displays[json]
            if (display != null && names.isNotEmpty()) others.putIfAbsent(display, names.first())
        }
        return ReportRedactor(servers, listOf(ownSub, foreignSub), values, named, others)
    }

    private val rawLog = listOf(
        "===== core.log.prev (previous service session) =====",
        "2026/12/03 10:00:00 [Info] outbound/vless[proxy]: dial tcp $ownHost:$ownPort: i/o timeout",
        "2026/12/03 10:00:01 [Info] outbound/trojan[proxy]: connection to $ownIp:$ownPort refused",
        "",
        "===== core.log =====",
        "2026/12/03 10:01:00 [Info] outbound/shadowsocks[foreign]: handshake with $foreignHost:$foreignPort failed: password=$foreignPassword",
        "2026/12/03 10:01:01 [Info] wireguard: peer $manualIp:$manualPort handshake did not complete, key $manualPrivateKey",
        "2026/12/03 10:01:02 [Info] subscription: fetching $ownSub",
        "2026/12/03 10:01:03 [Info] subscription: fetching $foreignSub",
        "2026/12/03 10:01:04 [Info] inbound/tun: new connection from $clientIp:53000 to 93.184.216.34:443",
        // Xray at info level names destinations in its own words.
        "2026/12/03 10:01:04 [Info] proxy/freedom: connection opened to tcp:$visitedHost:443, local endpoint 10.0.0.2:40000, remote endpoint 93.184.216.34:443",
        "2026/12/03 10:01:04 [Info] app/dispatcher: default route for udp:$routedHost:443",
        "2026/12/03 10:01:05 [Warn] webdav: login with password $webdavPassword failed",
        "2026/12/03 10:01:06 [Info] import vless://$ownUuid@$ownHost:$ownPort?security=tls#NL",
        "2026/12/03 10:01:07 [Error] java.lang.IllegalStateException: fetch https://$crashUrlHost/path/to/thing?token=$ownToken failed",
        "2026/12/03 10:01:08 [Info] socks: $customJsonHost:$customPort auth $customJsonPassword",
        "2026/12/03 10:01:08 [Info] outbound/vless[NL]: tls handshake with $ownSniHost ($ownIp) failed",
        "2026/12/03 10:01:09 [Info] selector: Foreign A failed, Manual WG failed, trying Custom X",
        "",
        "===== logcat (this app, last 2000 lines) =====",
        "12-03 10:01:09.000  1234  1250 W CrownRepair: dns lookup $ownHost -> $ownIp",
    ).joinToString("\n")

    private val report = """{"steps":{"servers":{"note":"$ownHost:$ownPort timed out, $foreignHost answered, Custom X skipped"}},"subscription":"$ownSub"}"""
    private val config = """{"sing_box":{"outbounds":[{"type":"vless","server":"$ownHost","server_port":$ownPort,"uuid":"$ownUuid"},
        {"type":"shadowsocks","tag":"Foreign A","server":"$foreignHost","password":"$foreignPassword"}],"dns":{"servers":[{"address":"https://$customJsonHost/dns-query"}]}}}"""

    private fun files(zip: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                out[entry.name] = String(input.readBytes(), Charsets.UTF_8)
            }
        }
        return out
    }

    private fun bundle(): Map<String, String> {
        val r = redactor()
        val meta = LogMeta(
            id = "0b9f6a2e-6d1c-4f3e-9a8b-7c6d5e4f3a2b",
            identities = listOf(TelemetryIdentity("c".repeat(64), "TESTHWID00000009")),
            reason = LogReason.REPAIR, vc = 1, vn = "1.0", core = "abcdef12", process = "ui",
        )
        val zip = LogBundle.assemble(
            meta, r.redactText(rawLog),
            listOf(LogBundle.REPORT to r.redactJson(report), LogBundle.CONFIG to r.redactJson(config)),
        )!!
        return files(zip)
    }

    @Test
    fun noSecretInAnyFile() {
        val files = bundle()
        assertEquals(listOf("meta.json", "log.txt", "report.json", "config.json"), files.keys.toList())
        for ((name, text) in files) {
            for (secret in secrets) {
                assertFalse("$name holds $secret:\n$text", text.contains(secret, ignoreCase = true))
            }
        }
    }

    @Test
    fun ownServersByLabelOthersNumbered() {
        val log = bundle().getValue("log.txt")
        assertTrue(log, log.contains("<server:Нидерланды 1>"))
        assertTrue(log, log.contains("<server:Нидерланды 2>"))
        assertTrue(log, log.contains("<server-1>"))
        assertTrue(log, log.contains("<server-2>"))
        assertTrue(log, log.contains("<subscription-1>"))
        assertTrue(log, log.contains("<subscription-2>"))
        // The JSON files stay valid JSON.
        JSONObject(bundle().getValue("report.json"))
        JSONObject(bundle().getValue("config.json"))
    }

    @Test
    fun aNameThatSpellsAnAddressIsNotUsed() {
        assertNull(ReportRedactor.namedLabel("NL $ownIp", ownIp))
        assertNull(ReportRedactor.namedLabel("node $ownHost", ownHost))
        // Dots, colons and brackets never reach a label; letters of any script do.
        assertEquals("<server:Берлин (2) x y>", ReportRedactor.namedLabel("Берлин (2) <x.y>", "berlin.example"))
        assertNull(ReportRedactor.namedLabel(" ... ", "x.example"))
    }

    @Test
    fun aNameThatSpellsAnyOfTheServersNamesIsNotUsed() {
        // The SNI alone would accept "NL <ip>"; with all of the profile's names it is refused.
        val names = ReportRedactor.serverNames(ownIp, ownSniProfile)
        assertTrue(names.toString(), ownSniHost in names)
        assertNull(ReportRedactor.namedLabel("NL $ownIp", names))
        // A compressed IPv6 address and a name longer than a label are still recognised.
        assertNull(ReportRedactor.namedLabel("2001:db8::1", "2001:db8::1"))
        val long = "node-01.very-long-provider-domain-name-test.example"
        assertNull(ReportRedactor.namedLabel("Server $long", long))
    }

    @Test
    fun portsOfTheWholeProfileAreFound() {
        assertTrue(customPort in ReportRedactor.serverPorts(customConfig))
        assertTrue(51234 in ReportRedactor.serverPorts("""{"type":"socks","server":"host-port-test.example:51234"}"""))
        // A full config inside a Custom profile: its outbounds only, not its DNS servers or route rules.
        val full = JSONObject().put("type", "custom").put("subtype", "fullconfig").put(
            "config",
            """{"dns":{"servers":[{"address":"tls://8.8.8.8"}]},"route":{"rules":[{"domain":["$routedHost"]}]},"outbounds":[{"type":"vless","server":"$customJsonHost","server_port":$customPort}]}""",
        ).toString()
        assertEquals(setOf(customJsonHost), ReportRedactor.serverNames("", full))
        // Its endpoints are servers too (sing-box 1.11+ WireGuard).
        val wgHost = "wg-endpoint-test.example"
        val wgKey = "wGeNdPoInTpRiVaTeKeY0123456789abcdefABCDEF0="
        val endpoint = JSONObject().put("type", "custom").put("subtype", "fullconfig").put(
            "config",
            """{"endpoints":[{"type":"wireguard","private_key":"$wgKey","peers":[{"address":"$wgHost","port":51820}]}],"outbounds":[{"type":"direct"}],"route":{"rules":[{"domain":["$routedHost"]}]}}""",
        ).toString()
        assertEquals(setOf(wgHost), ReportRedactor.serverNames("", endpoint))
        assertTrue(51820 in ReportRedactor.serverPorts(endpoint))
        assertTrue(wgKey in ReportRedactor.secretValues(endpoint))
        assertEquals(setOf(20000, 30000, 443), ReportRedactor.serverPorts("""{"type":"hysteria2","server_ports":"20000:30000","server_port":443}"""))
        assertTrue(customJsonHost in ReportRedactor.serverNames("", customConfig))
        assertTrue(customJsonPassword in ReportRedactor.secretValues(customConfig))
    }

    @Test
    fun onlyUncommonPortsAreSecrets() {
        assertEquals("48443", ReportRedactor.portSecret(48443))
        assertNull(ReportRedactor.portSecret(443))
        assertNull(ReportRedactor.portSecret(8443))
        assertNull(ReportRedactor.portSecret(0))
        assertNull(ReportRedactor.portSecret(70000))
    }

    @Test
    fun withoutNamesEveryServerIsNumberedAsBefore() {
        val plain = ReportRedactor(listOf(ownHost, foreignHost), emptyList())
        assertEquals("dial <server-1> then <server-2>", plain.redact("dial $ownHost then $foreignHost"))
    }
}
