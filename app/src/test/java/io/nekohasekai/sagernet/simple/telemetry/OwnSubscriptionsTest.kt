package io.nekohasekai.sagernet.simple.telemetry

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

    private val domains = listOf("example.org", "10.0.2.2", "::1")

    private val device = DeviceDetails(hwid = "android-id", os = "Android", osVersion = "17", model = "Pixel")

    @Test
    fun domainAndItsSubdomainsAreOwn() {
        assertTrue(OwnSubscriptions.isOwn("https://example.org/AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("https://sub.EXAMPLE.org:8443/AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("http://a.b.example.org./AbCd1234", domains))
        assertTrue(OwnSubscriptions.isOwn("https://user:pw@example.org/AbCd1234", domains))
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
        // A host name entry made of digits never matches an IP literal by suffix.
        assertFalse(OwnSubscriptions.isOwn("http://10.0.2.2/AbCd1234", listOf("0.2.2")))
        assertTrue(OwnSubscriptions.isOwn("https://[0:0::1]:8443/AbCd1234", domains))
        assertFalse(OwnSubscriptions.isOwn("https://[::2]/AbCd1234", domains))
    }

    @Test
    fun buildDomainsAreNormalizedLikeHosts() {
        assertEquals("example.org", OwnSubscriptions.normalizeDomain(" *.Example.org. "))
        assertEquals("::1", OwnSubscriptions.normalizeDomain("[0:0:0::1]"))
        assertNull(OwnSubscriptions.normalizeDomain(" "))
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
        assertEquals(listOf("x-hwid" to "id"), OwnSubscriptions.hopHeaders("CDN.Example.org.", "id", domains))
        assertEquals(listOf("x-hwid" to "id"), OwnSubscriptions.hopHeaders("10.0.2.2", "id", domains))
        assertEquals(emptyList<Pair<String, String>>(), OwnSubscriptions.hopHeaders("127.0.0.1", "id", domains))
        assertEquals(emptyList<Pair<String, String>>(), OwnSubscriptions.hopHeaders("example.org.evil.net", "id", domains))
    }

    @Test
    fun configParsesTheBuildValues() {
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val config = TelemetryConfig.parse("https://10.0.2.2:24100", "10.0.2.2,Example.org", "k1:$key,bad,k2:AAAA")
        assertTrue(config.configured)
        assertEquals("https://10.0.2.2:24100", config.url)
        assertEquals("10.0.2.2", config.host)
        assertEquals(listOf("10.0.2.2", "example.org"), config.domains)
        assertEquals(listOf("k1"), config.keys.map { it.kid })
        assertEquals("https://t.example.org", TelemetryConfig.parse("https://T.example.org", "example.org", "").url)
        assertEquals("::1", TelemetryConfig.parse("https://[::1]:8443", "::1", "").host)
        assertFalse(TelemetryConfig.parse("", "example.org", "").configured)
        assertFalse(TelemetryConfig.parse("http://t.example.org", "example.org", "").configured)
    }
}
