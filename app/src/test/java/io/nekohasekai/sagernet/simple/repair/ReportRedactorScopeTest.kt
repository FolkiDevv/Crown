package io.nekohasekai.sagernet.simple.repair

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the cleaning takes and what it leaves (C8 check F1, F2): only real credentials become secret values — never a
 * profile, group, history or rule `id` — and the names of the other profiles (foreign, manual, Custom) become their
 * server's label, whole names only. All values are made up.
 */
class ReportRedactorScopeTest {

    private val ownHost = "nl1.own-scope-test.example"
    private val userUuid = "b1a2c3d4-0000-4abc-8def-00000000beef"

    // As the app stores an «Auto» profile: its members by profile id, numbers.
    private val autoProfile =
        """{"type":"autoselector","name":"Auto","gid":3,"gids":[3,4],"pinned_id":2,"passive":true,"history":[{"id":1,"ms":120},{"id":2},{"id":5},{"id":6},{"id":19},{"id":20}]}"""
    private val ownProfile = """{"type":"vless","name":"Own 1","server":"$ownHost","server_port":443,"uuid":"$userUuid"}"""

    private fun ownRedactor(vararg more: String): ReportRedactor {
        val profiles = listOf(autoProfile, ownProfile) + more
        val servers = LinkedHashSet<String>()
        val secrets = LinkedHashSet<String>()
        for (json in profiles) {
            servers += ReportRedactor.serverNames(JSONObject(json).optString("server"), json)
            secrets += ReportRedactor.secretValues(json)
        }
        return ReportRedactor(servers, emptyList(), secrets, mapOf(ownHost to "Own 1"))
    }

    @Test
    fun theAutoselectorsHistoryIdsAreNoSecrets() {
        assertEquals(emptySet<String>(), ReportRedactor.secretValues(autoProfile))
        val r = ownRedactor()
        assertEquals(
            "2026/12/03 17:16:01 [Info] outbound/vless[Own 1]: dial <server:Own 1>:443 in 19 ms, 2 of 20, /19 /20",
            r.redact("2026/12/03 17:16:01 [Info] outbound/vless[Own 1]: dial $ownHost:443 in 19 ms, 2 of 20, /19 /20"),
        )
        assertEquals("12-03 17:16:05.006  1234  1250 I Auto: picked 5 then 6", r.redact("12-03 17:16:05.006  1234  1250 I Auto: picked 5 then 6"))
    }

    @Test
    fun aNumericProfileIdBesideARealUserIdOnlyTheUserIdIsSecret() {
        // A Custom profile with an Xray config: the user id sits in vnext[].users[].id; the profile has a number id, and the
        // routing section (not a server of the profile) is not walked.
        val xray = """{"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"xr.custom-scope-test.example","port":443,"users":[{"id":"$userUuid","encryption":"none"}]}]}},""" +
            """{"protocol":"trojan","settings":{"servers":[{"address":"tr.custom-scope-test.example","port":443,"password":"Tr0janPassScope"}]}}],""" +
            """"routing":{"rules":[{"id":"rule-direct","outboundTag":"direct"}]}}"""
        val custom = JSONObject().put("id", 7).put("type", "custom").put("name", "My Xray").put("config", xray).toString()
        val values = ReportRedactor.secretValues(custom)
        assertTrue(values.toString(), values.containsAll(listOf(userUuid, "Tr0janPassScope")))
        assertFalse(values.toString(), "7" in values || "rule-direct" in values)
        // A user id of Xray that is not in the UUID form (Xray maps any string to one) is still a credential in users[].
        val named = """{"outbounds":[{"protocol":"vmess","settings":{"vnext":[{"users":[{"id":"just-a-user-pass","alterId":0}]}]}}]}"""
        assertEquals(setOf("just-a-user-pass"), ReportRedactor.secretValues(JSONObject().put("type", "custom").put("config", named).toString()))
        // A string id is a credential wherever it sits; a number never.
        assertEquals(setOf(userUuid), ReportRedactor.secretValues("""{"id":"$userUuid","group":{"id":12}}"""))
        assertEquals(emptySet<String>(), ReportRedactor.secretValues("""{"id":12,"users":[{"id":34}]}"""))
    }

    /**
     * The app's own Xray VLESS profile keeps its id flat in `settings` (XrayVless.settingsJson), and Xray takes any string
     * or the UUID form without dashes (review V1): masked in the log and in config.json, beside a number id that stays.
     */
    @Test
    fun aFlatXrayVlessIdOfAnyForm() {
        val dashless = "0123456789abcdef0123456789abcdef"
        for (id in listOf("alice-pass-2024", dashless)) {
            val host = "flat.scope-test.example"
            val profile = """{"protocol":"vless","settings":{"address":"$host","port":443,"id":"$id","encryption":"none"},"history":[{"id":3}]}"""
            assertEquals(setOf(id), ReportRedactor.secretValues(profile))
            val r = ReportRedactor(ReportRedactor.serverNames(host, profile), emptyList(), ReportRedactor.secretValues(profile))
            val config = r.redactJson("""{"xray":{"outbounds":[$profile]},"n":3}""")
            assertFalse(config, config.contains(id))
            assertEquals(3, JSONObject(config).getInt("n"))
            assertEquals("[Warn] vless: user <redacted> rejected after 3 s", r.redact("[Warn] vless: user $id rejected after 3 s"))
        }
    }

    @Test
    fun settingsThatMerelyContainKeyOrAuthAreNoSecrets() {
        val openvpn = """{"type":"openvpn","key_direction":1,"rekey_after_time":3600,"rekey_timeout":20,"auth_retry":"nointeract","password_authentication_disabled":true,"bypass_domain":["lan"]}"""
        assertEquals(emptySet<String>(), ReportRedactor.secretValues(openvpn))
        assertEquals(setOf("Pr1vKeyScope="), ReportRedactor.secretValues("""{"private_key":"Pr1vKeyScope=","key_direction":1}"""))
    }

    /**
     * A short real password stays masked where it stands as a credential, and wherever it stands alone: a whole number
     * or word, never inside a longer one. A long numeric one is not taken out of a longer number (a timestamp).
     */
    @Test
    fun aShortRealPassword() {
        val socks = """{"type":"socks","server":"s.scope-test.example","password":4321}"""
        val letters = """{"type":"http","server":"h.scope-test.example","password":"qz7"}"""
        val long = """{"type":"socks","server":"l.scope-test.example","password":"98765432"}"""
        val r = ownRedactor(socks, letters, long)
        assertEquals("[Warn] socks: password=<redacted> rejected", r.redact("[Warn] socks: password=4321 rejected"))
        assertEquals("[Warn] rejected credential <redacted>", r.redact("[Warn] rejected credential 4321"))
        assertEquals("[Info] 14321 4321ms v4321 1.4321 10.0.43.21", r.redact("[Info] 14321 4321ms v4321 1.4321 10.0.43.21"))
        assertEquals("[Warn] rejected <redacted>, qz77 ok", r.redact("[Warn] rejected qz7, qz77 ok"))
        assertEquals("[Warn] id<redacted> x", r.redact("[Warn] id98765432 x"))
        assertEquals("[Info] at 1798765432123 ms", r.redact("[Info] at 1798765432123 ms"))
        // As a JSON value under its credential key it is masked as well.
        assertEquals("<redacted>", JSONObject(r.redactJson("""{"password":4321}""")).get("password"))
    }

    @Test
    fun reportNumbersAndTimestampsAreUntouched() {
        val r = ownRedactor()
        val report = """{"format":2,"servers":{"total":19,"ok":1},"elapsed_ms":20,"steps":[{"elapsed_ms":5,"at":"17:16:06"}]}"""
        val out = JSONObject(r.redactJson(report))
        assertEquals(2, out.getInt("format"))
        assertEquals(19, out.getJSONObject("servers").getInt("total"))
        assertEquals(1, out.getJSONObject("servers").getInt("ok"))
        assertEquals(20, out.getInt("elapsed_ms"))
        assertEquals(5, out.getJSONArray("steps").getJSONObject(0).getInt("elapsed_ms"))
        assertEquals("17:16:06", out.getJSONArray("steps").getJSONObject(0).getString("at"))
        val config = """{"route":{"rules":[{"ip_cidr":["10.0.0.0/19","172.16.0.0/20"]}]}}"""
        assertEquals(
            "10.0.0.0/19",
            JSONObject(r.redactJson(config)).getJSONObject("route").getJSONArray("rules").getJSONObject(0).getJSONArray("ip_cidr").getString(0),
        )
    }

    // ------------------------------------------------------------------------------------------------ F2: names

    private val foreignHost = "edge.foreign-scope-test.example"
    private val manualIp = "203.0.113.45"
    private val customHost = "custom.scope-test.example"

    /** Own "Own 1"; the others by display name → server (RepairReportExport.redactor with hideNames). */
    private fun namesRedactor(others: Map<String, String>): ReportRedactor {
        val servers = listOf(ownHost) + others.values.distinct()
        return ReportRedactor(servers, emptyList(), emptyList(), mapOf(ownHost to "Own 1"), others)
    }

    @Test
    fun aNameThatIsItsHostGetsTheHostsLabel() {
        val r = namesRedactor(mapOf(foreignHost to foreignHost, "Manual" to manualIp))
        assertEquals("[Info] dial <server-1> ok, <server-2> down", r.redact("[Info] dial $foreignHost ok, Manual down"))
    }

    @Test
    fun aNameWithSpacesAndEmoji() {
        val r = namesRedactor(mapOf("🇩🇪 Германия Fast" to foreignHost, "My  custom" to customHost))
        assertEquals(
            "[Info] outbound/vless[<server-1>]: selected; <server-2> next",
            r.redact("[Info] outbound/vless[🇩🇪 Германия Fast]: selected; My  custom next"),
        )
        // In the JSON files too: a value and a key.
        val config = JSONObject(r.redactJson("""{"outbounds":[{"tag":"🇩🇪 Германия Fast"}],"stats":{"My  custom":3}}"""))
        assertEquals("<server-1>", config.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        assertEquals(3, config.getJSONObject("stats").getInt("<server-2>"))
    }

    @Test
    fun aNameInsideAnotherNameIsTheLongerOne() {
        val r = namesRedactor(mapOf("Germany" to foreignHost, "Germany 2" to manualIp))
        assertEquals("[Info] <server-2> down → <server-1> up", r.redact("[Info] Germany 2 down → Germany up"))
        // Whole tokens, case as written: a part of a word or another spelling stays.
        assertEquals("[Info] Germanyx germany GERMANY", r.redact("[Info] Germanyx germany GERMANY"))
        // Inside an own server's name it is the own name.
        val own = ReportRedactor(listOf(ownHost, foreignHost), emptyList(), emptyList(), mapOf(ownHost to "Fast Germany"), mapOf("Germany" to foreignHost))
        assertEquals("[Info] Fast Germany ok, <server-1> down", own.redact("[Info] Fast Germany ok, Germany down"))
    }

    /**
     * A common word: matched as a whole token in its case only ("Home" leaves "home" and "Homeless"); the words the
     * app and the core write themselves (tags such as "proxy", "direct", in any case) are never names; a name under
     * three characters ("DE") is not replaced: it would take ordinary text and spells no address.
     */
    @Test
    fun aCommonWordAndShortNames() {
        val r = namesRedactor(mapOf("Home" to foreignHost, "Proxy" to manualIp, "direct" to manualIp, "DE" to customHost, "Own 1" to customHost))
        assertEquals("[Info] <server-1> up; home Homeless", r.redact("[Info] Home up; home Homeless"))
        assertEquals("[Info] outbound/direct[direct]: Proxy proxy", r.redact("[Info] outbound/direct[direct]: Proxy proxy"))
        assertEquals("[Info] DE 2 down", r.redact("[Info] DE 2 down"))
        assertNull(ReportRedactor.otherName("DE"))
        assertNull(ReportRedactor.otherName("  Direct "))
        assertEquals("Fra", ReportRedactor.otherName(" Fra "))
        // A name that is also an own server's name is left to the own one.
        assertEquals("[Info] Own 1 ok", r.redact("[Info] Own 1 ok"))
    }
}
