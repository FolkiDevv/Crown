package io.nekohasekai.sagernet.simple.telemetry

import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The backend's contract vectors (backend commit c30855c, unchanged at 4f1f8b9c; `contract/vectors/`, copied as they are into
 * `src/test/resources/telemetry/contract/vectors/`) through the real check: every vector of `signatures.json`, and
 * every case of `values.json` signed with the vectors' own test key `t1` (test-only; never in a build). The JVM runs
 * the same BouncyCastle code the app ships, so these also stand for API 24 (D7).
 */
class RemoteChangeVectorsTest {

    private fun resource(name: String): JSONObject = JSONObject(
        javaClass.getResourceAsStream("/telemetry/contract/vectors/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }
    )

    private val signatures = resource("signatures.json")
    private val values = resource("values.json")

    private fun keys(text: String): List<TelemetryKey> = text.split(',').filter { it.isNotBlank() }.map { entry ->
        val (kid, pub) = entry.split(':', limit = 2)
        TelemetryKey(kid, Base64.getUrlDecoder().decode(pub))
    }

    private fun strings(array: JSONArray?): List<String> = (0 until (array?.length() ?: 0)).map { array!!.getString(it) }

    private fun state(client: JSONObject): RemoteCheckState {
        val pairs = client.getJSONArray("pairs").let { a ->
            (0 until a.length()).map { a.getJSONObject(it).let { p -> TelemetryIdentity(p.getString("sub"), p.getString("hwid")) } }
        }
        val lastN = client.optLong("last_n", 0)
        val history = strings(client.optJSONArray("history")).toSet()
        return RemoteCheckState(
            keys = keys(client.getString("keys")),
            pairs = pairs,
            lastN = { hwid -> if (pairs.any { it.hwid == hwid }) lastN else 0L },
            known = { it in history },
            nowMs = client.getLong("now_ms"),
            ownServers = strings(client.getJSONArray("own_servers")).toSet(),
        )
    }

    private fun signed(json: JSONObject) = TelemetryProtocol.SignedChange(json.getString("kid"), json.getString("payload"), json.getString("sig"))

    private fun outcome(verdict: RemoteVerdict): String? = when (verdict) {
        is RemoteVerdict.Accepted -> null
        is RemoteVerdict.Rejected -> verdict.reason
    }

    @Test
    fun everySignatureVector() {
        val vectors = signatures.getJSONArray("vectors")
        assertTrue(vectors.length() >= 30)
        val failures = ArrayList<String>()
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val expected = v.getJSONObject("expected")
            val want = if (expected.getBoolean("accept")) null else expected.getString("reason")
            val got = outcome(RemoteChangeCheck.check(signed(v.getJSONObject("change")), state(v.getJSONObject("client"))))
            if (got != want) failures.add("${v.getString("name")}: expected $want, got $got")
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun anAcceptedVectorKeepsItsValues() {
        val v = (0 until signatures.getJSONArray("vectors").length())
            .map { signatures.getJSONArray("vectors").getJSONObject(it) }.first { it.getString("name") == "valid" }
        val verdict = RemoteChangeCheck.check(signed(v.getJSONObject("change")), state(v.getJSONObject("client")))
        val change = (verdict as RemoteVerdict.Accepted).change
        val text = JSONObject(v.getString("payload_text"))
        assertEquals(text.getString("id"), change.id)
        assertEquals(text.getLong("n"), change.n)
        assertEquals(text.getJSONObject("settings").getInt("mtu"), change.settings.mtu)
        assertEquals("smart", change.settings.trafficMode)
        assertEquals(listOf(RemoteChangeCheck.UPDATE_SUBSCRIPTION, RemoteChangeCheck.SELECT_SERVER), change.actions.map { it.action })
    }

    // values.json: each case signed with t1 into a change that is otherwise valid.

    private val client: JSONObject = signatures.getJSONArray("vectors").getJSONObject(0).getJSONObject("client")
    private val seed: ByteArray = Base64.getUrlDecoder().decode(signatures.getJSONObject("test_keys").getJSONObject("t1").getString("seed"))
    private var counter = 0

    private fun sign(settings: Any?, actions: Any?): TelemetryProtocol.SignedChange {
        val pair = client.getJSONArray("pairs").getJSONObject(0)
        val now = client.getLong("now_ms")
        counter++
        val payload = JSONObject()
            .put("id", "9b2e4c6a-1d3f-4a5b-8c7d-%012d".format(counter))
            .put("n", client.getLong("last_n") + counter)
            .put("sub", pair.getString("sub"))
            .put("hwid", pair.getString("hwid"))
            .put("iat", now - 60_000)
            .put("exp", now + 86_400_000)
            .put("author_tag", "operator")
        if (settings != null) payload.put("settings", settings)
        if (actions != null) payload.put("actions", actions)
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val message = "crown-remote-change/v1\n".toByteArray(Charsets.US_ASCII) + bytes
        val sig = ByteArray(64)
        Ed25519.sign(seed, 0, message, 0, message.size, sig, 0)
        return TelemetryProtocol.SignedChange(
            "t1",
            Base64.getEncoder().encodeToString(bytes),
            Base64.getUrlEncoder().withoutPadding().encodeToString(sig),
        )
    }

    private fun check(settings: Any?, actions: Any?): String? = outcome(RemoteChangeCheck.check(sign(settings, actions), state(client)))

    private fun fieldCases(field: String, change: (Any?) -> Pair<Any?, Any?>) {
        val cases = values.getJSONArray(field)
        assertTrue(cases.length() > 0)
        val failures = ArrayList<String>()
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val value = case.get("value")
            val (settings, actions) = change(value)
            val got = check(settings, actions)
            val ok = if (case.getBoolean("valid")) got == null else got == RemoteChangeCheck.INVALID_VALUE
            if (!ok) failures.add("$field $value: valid=${case.getBoolean("valid")}, got $got")
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun valuesDns() {
        fieldCases("dns") { JSONObject().put("remote_dns", it) to null }
        fieldCases("dns") { JSONObject().put("direct_dns", it) to null }
    }

    @Test
    fun valuesMtu() = fieldCases("mtu") { JSONObject().put("mtu", it) to null }

    @Test
    fun valuesSubAutoUpdate() = fieldCases("sub_auto_update") { JSONObject().put("sub_auto_update", it) to null }

    @Test
    fun valuesPackage() = fieldCases("package") {
        JSONObject().put("split_tunnel", JSONObject().put("enabled", true).put("bypass", true).put("packages", JSONArray().put(it))) to null
    }

    @Test
    fun valuesServerName() = fieldCases("server_name") {
        null to JSONArray().put(JSONObject().put("action", "select_server").put("server", JSONObject().put("name", it)))
    }

    @Test
    fun valuesOwnServersAreTheVectorsOwn() {
        assertEquals(strings(values.getJSONArray("own_servers")).toSet(), strings(client.getJSONArray("own_servers")).toSet())
    }

    @Test
    fun valuesChangeCases() {
        val cases = values.getJSONArray("change")
        val failures = ArrayList<String>()
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val want = if (case.isNull("reason")) null else case.getString("reason")
            val got = check(case.opt("settings"), case.opt("actions"))
            if (got != want) failures.add("${case.getString("name")}: expected $want, got $got")
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** Review A-S1/A-S3: IPv4 tails of IPv6 literals are digits only and never before a trailing `::`. */
    @Test
    fun ipv6WithIpv4Tails() {
        assertTrue(RemoteChangeCheck.dnsValid("udp://[::ffff:1.2.3.4]:53"))
        for (bad in listOf("udp://[::1.2.3.a]:53", "udp://[::1.2.3.-1]:53", "udp://[::+1.+2.+3.+4]:53", "udp://[1.2.3.4::]:53", "udp://[2001:db8:1.2.3.4::]:53")) {
            assertTrue(bad, !RemoteChangeCheck.dnsValid(bad))
        }
    }

    /** Review A-S2: a change whose signature fails still names its id and n (from the unverified payload) in its result. */
    @Test
    fun aBadSignatureKeepsTheUnverifiedIdAndN() {
        val v = (0 until signatures.getJSONArray("vectors").length())
            .map { signatures.getJSONArray("vectors").getJSONObject(it) }.first { it.getString("name") == "wrong_key" }
        val verdict = RemoteChangeCheck.check(signed(v.getJSONObject("change")), state(v.getJSONObject("client"))) as RemoteVerdict.Rejected
        val text = JSONObject(v.getString("payload_text"))
        assertEquals(RemoteChangeCheck.BAD_SIGNATURE, verdict.reason)
        assertEquals(text.getString("id"), verdict.id)
        assertEquals(text.getLong("n"), verdict.n)
    }

    /** Review V2 / r2 F6: the notification shows each DNS address of a list as scheme and host only, kept short. */
    @Test
    fun dnsIsShownAsSchemeAndHost() {
        assertEquals("https://dns.example", RemoteChangeText.dnsShown("https://user:pw@dns.example:8443/dns-query?x=1"))
        assertEquals("udp://[2001:db8::1]", RemoteChangeText.dnsShown("udp://[2001:db8::1]:53"))
        assertEquals("local", RemoteChangeText.dnsShown("local"))
        assertEquals(
            "1.1.1.1, https://dns.example, tls://dns2.example",
            RemoteChangeText.dnsShown("1.1.1.1,https://dns.example/x, tls://dns2.example"),
        )
        // Review r3 R3-2: a comma inside the user info is not a list separator (no part of the credential shown).
        assertEquals("https://dns.example", RemoteChangeText.dnsShown("https://user:p,ss@dns.example/q"))
        // Review r3 N3-1: nor is a comma inside a DoH path (the rest of the path is not shown).
        assertEquals("https://dns.example", RemoteChangeText.dnsShown("https://dns.example/q,abc123token"))
        // Review r4 R4-1: a hex token with a colon is no IPv6 address.
        assertEquals("https://dns.example", RemoteChangeText.dnsShown("https://dns.example/dns-query,cafe:f00d"))
        // Review r5 N5-1: nor one that looks like an IP literal (a remote value is one address).
        assertEquals("https://dns.example", RemoteChangeText.dnsShown("https://dns.example/q,dead::beef"))
        assertEquals("https://dns.example", RemoteChangeText.dnsShown("https://dns.example/q,10.1.2.3"))
        assertEquals("1.1.1.1, [2001:db8::1], local", RemoteChangeText.dnsShown("1.1.1.1, [2001:db8::1],local"))
        assertTrue(RemoteChangeText.dnsShown(List(40) { "https://host$it.example/q" }.joinToString(",")).length <= 160)
    }
}
