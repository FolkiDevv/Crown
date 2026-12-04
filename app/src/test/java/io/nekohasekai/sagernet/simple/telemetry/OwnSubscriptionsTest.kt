package io.nekohasekai.sagernet.simple.telemetry

import crown.telemetry.TelemetryBuildValues
import io.nekohasekai.sagernet.group.DeviceDetails
import io.nekohasekai.sagernet.group.RequestIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Own subscriptions, their identity pairs and HWID headers (add-proactive-telemetry D11, tasks 7.2, 7.4). */
class OwnSubscriptionsTest {

    /** The hashes as the app gets them: through the build's own check, as BuildConfig carries them. */
    private val domains = TelemetryConfig.parse(
        "https://t.example.org",
        TelemetryBuildValues.parse("https://t.example.org", " Example.org ,sub.example.org., 10.0.2.2,[0:0::1]", null).domains,
        "",
    ).domainHashes

    private val device = DeviceDetails(hwid = "android-id", os = "Android", osVersion = "17", model = "Pixel")

    @Test
    fun theBuildCarriesOnlyHashes() {
        val built = TelemetryBuildValues.parse("https://t.example.org", "example.org,sub.example.org", null).domains
        assertFalse(built.contains("example"))
        assertEquals(listOf("example.org", "sub.example.org").map(OwnSubscriptions::domainHash), built.split(','))
        assertEquals(4, domains.size)
    }

    @Test
    fun hostHashIsSha256OfThePrefixedHost() {
        // printf 'crown-domain:example.org' | sha256sum
        assertEquals(
            "7136626caeb8dac9a9b8037fe1c1decefc784821b3217b0cb87c16e627c258b1",
            OwnSubscriptions.domainHash("example.org"),
        )
        assertEquals(TelemetryBuildValues.domainHash("example.org"), OwnSubscriptions.domainHash("example.org"))
    }

    @Test
    fun onlyTheExactHostIsOwn() {
        assertTrue(OwnSubscriptions.isOwn("https://example.org/AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("https://EXAMPLE.org:8443/AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("http://sub.example.org./AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("https://user:pw@example.org/AbCd1234", domains))
        // Subdomains of a listed host are not own: only the exact host counts.
        assertFalse(OwnSubscriptions.isOwn("https://cdn.example.org/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("http://a.sub.example.org/AbCd1234", domains))
        // Neither is the parent of a listed host.
        assertFalse(OwnSubscriptions.isOwn("https://org/AbCd1234", domains))
    }

    @Test
    fun lookalikesAreForeign() {
        assertFalse(OwnSubscriptions.isOwn("https://notexample.org/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("https://example.org.evil.net/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("https://example.org@evil.net/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("https://evil.net/example.org", domains))
        assertFalse(OwnSubscriptions.isOwn("content://example.org/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("not a url", domains))
        assertFalse(OwnSubscriptions.isOwn("https://example.org/AbCd1234", emptyList()))
    }

    @Test
    fun ipLiteralsMatchOnlyThemselves() {
        assertTrue(OwnSubscriptions.isOwn("http://10.0.2.2:24150/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("http://110.0.2.2/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("http://127.0.0.1:24150/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("http://10.0.2.2/AbCd1234", listOf(OwnSubscriptions.domainHash("0.2.2"))))
        assertTrue(OwnSubscriptions.isOwn("https://[0:0::1]:8443/AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("https://[::1]/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("https://[::2]/AbCd1234", domains))
    }

    /** The build hashes a host as OkHttp gives it for a URL, or a host from the build would never match. */
    @Test
    fun buildHostsAreNormalizedLikeUrlHosts() {
        for (literal in listOf("0:0:0::1", "2001:DB8:0:0:1:0:0:1", "2001:db8::0:1", "fe80:0:0:0:0:0:0:0", "::", "::ffff:10.0.2.2", "1:2:3:4:5:6:7:8")) {
            assertEquals(literal, OwnSubscriptions.hostOf("http://[$literal]/"), TelemetryBuildValues.normalizeHost("[$literal]"))
        }
        assertEquals("example.org", TelemetryBuildValues.normalizeHost(" Example.ORG. "))
        assertNull(TelemetryBuildValues.normalizeHost("*.example.org"))
        assertNull(TelemetryBuildValues.normalizeHost(".example.org"))
        assertNull(TelemetryBuildValues.normalizeHost("[::g]"))
    }

    @Test
    fun shortUuidIsTheLastSegmentOrTheOneBeforeAClientType() {
        assertEquals("AbCd1234", OwnSubscriptions.shortUuid("https://example.org/AbCd1234"))
        assertEquals("AbCd1234", OwnSubscriptions.shortUuid("https://example.org/sub/AbCd1234/"))
        assertEquals("AbCd1234", OwnSubscriptions.shortUuid("https://example.org/AbCd1234/v2ray-json"))
        assertEquals("AbCd1234", OwnSubscriptions.shortUuid("https://example.org/AbCd1234/Singbox?x=1#f"))
        assertNull(OwnSubscriptions.shortUuid("https://example.org/"))
        assertNull(OwnSubscriptions.shortUuid("https://example.org/a%20b"))
    }

    @Test
    fun hashIsSha256OfThePrefixedShortUuid() {
        // printf 'crown-telemetry:AbCdEf0123456789' | sha256sum
        assertEquals(
            "7b49049237ebf78448b0df3c825ff0c27ed43bc3be4a88ee34726225e1507620",
            OwnSubscriptions.subHash("AbCdEf0123456789"),
        )
    }

    @Test
    fun effectiveHwidTakesCustomParamsThenTheGroup() {
        assertEquals("android-id", OwnSubscriptions.effectiveHwid(device, "", ""))
        assertEquals("custom", OwnSubscriptions.effectiveHwid(device, "os=X, HWID=custom", ""))
        assertEquals("group", OwnSubscriptions.effectiveHwid(device, "hwid=custom", "group"))
        assertEquals("custom", OwnSubscriptions.effectiveHwid(device, "hwid=custom", "bad\nvalue"))
    }

    @Test
    fun twoOwnSubscriptionsAndAForeignOneGiveTwoPairs() {
        val groups = listOf(
            "https://example.org/AAAA1111" to "hwid-1",
            "https://foreign.net/BBBB2222" to "hwid-f",
            "https://sub.example.org/CCCC3333/json" to "hwid-2",
            "https://example.org/AAAA1111" to "hwid-1",
            "https://example.org/" to "hwid-3",
            "https://example.org/DDDD4444" to "",
        )
        val asked = ArrayList<String>()
        val pairs = OwnSubscriptions.identities(groups, domains, { it.first }) { asked.add(it.first); it.second }
        assertEquals(
            listOf(
                TelemetryIdentity(OwnSubscriptions.subHash("AAAA1111"), "hwid-1"),
                TelemetryIdentity(OwnSubscriptions.subHash("CCCC3333"), "hwid-2"),
            ),
            pairs,
        )
        assertTrue(pairs.all { it.sub.matches(Regex("[0-9a-f]{64}")) })
        assertFalse(asked.any { "foreign" in it })
    }

    @Test
    fun ownSubscriptionForcesTheHwidWhenTheSwitchesSendNone() {
        val off = RequestIdentity("ua", sendHwid = false, device = device)
        assertEquals("android-id", OwnSubscriptions.forcedHwid("https://sub.example.org/AAAA1111", off, domains))
        assertEquals("android-id", OwnSubscriptions.forcedHwid("http://10.0.2.2:24150/AAAA1111", off, domains))
        assertNull(OwnSubscriptions.forcedHwid("http://127.0.0.1:24150/x", off, domains))
        assertNull(OwnSubscriptions.forcedHwid("https://sub.example.org/x", off, emptyList()))
        // The switches already send the HWID headers to every hop: nothing more to add.
        val on = RequestIdentity("ua", sendHwid = true, device = device)
        assertNull(OwnSubscriptions.forcedHwid("https://sub.example.org/x", on, domains))
        // An empty or broken HWID is never sent, as headers() would drop it.
        val blank = RequestIdentity("ua", sendHwid = false, device = device.copy(hwid = "a\nb"))
        assertNull(OwnSubscriptions.forcedHwid("https://sub.example.org/x", blank, domains))
    }

    @Test
    fun forcedHwidGoesOnlyToOwnHops() {
        assertEquals(listOf("x-hwid" to "id"), OwnSubscriptions.hopHeaders("sub.example.org", "id", domains))
        assertEquals(listOf("x-hwid" to "id"), OwnSubscriptions.hopHeaders("SUB.Example.org.", "id", domains))
        assertEquals(emptyList<Pair<String, String>>(), OwnSubscriptions.hopHeaders("cdn.example.org", "id", domains))
        assertEquals(listOf("x-hwid" to "id"), OwnSubscriptions.hopHeaders("10.0.2.2", "id", domains))
        assertEquals(emptyList<Pair<String, String>>(), OwnSubscriptions.hopHeaders("127.0.0.1", "id", domains))
        assertEquals(emptyList<Pair<String, String>>(), OwnSubscriptions.hopHeaders("example.org.evil.net", "id", domains))
    }

    @Test
    fun configParsesTheBuildValues() {
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val ip = OwnSubscriptions.domainHash("10.0.2.2")
        val name = OwnSubscriptions.domainHash("example.org")
        // A plain host or a broken hash in BuildConfig is skipped: the build only ever writes hashes.
        val config = TelemetryConfig.parse("https://10.0.2.2:24100", "$ip, ${name.uppercase()},example.org,${ip.drop(1)},$ip", "k1:$key,bad,k2:AAAA")
        assertTrue(config.configured)
        assertEquals("https://10.0.2.2:24100", config.url)
        assertEquals("10.0.2.2", config.host)
        assertEquals(listOf(ip, name), config.domainHashes)
        assertEquals(listOf("k1"), config.keys.map { it.kid })
        assertEquals("https://t.example.org", TelemetryConfig.parse("https://T.example.org", "example.org", "").url)
        assertEquals("::1", TelemetryConfig.parse("https://[::1]:8443", "::1", "").host)
        assertFalse(TelemetryConfig.parse("", "example.org", "").configured)
        assertFalse(TelemetryConfig.parse("http://t.example.org", "example.org", "").configured)
    }
}
