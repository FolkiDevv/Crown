package io.nekohasekai.sagernet.simple.telemetry

import crown.telemetry.TelemetryBuildValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/** The build-time check of the telemetry values: the same code buildSrc runs (add-proactive-telemetry D2, tasks 7.1). */
class TelemetryBuildValuesTest {

    private val key32 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7).toByte() })

    private fun failure(url: String?, domains: String? = "example.org", keys: String? = null): String {
        try {
            TelemetryBuildValues.parse(url, domains, keys)
        } catch (e: IllegalArgumentException) {
            return e.message.orEmpty()
        }
        fail("expected the build to fail for url=$url domains=$domains keys=$keys")
        error("unreachable")
    }

    @Test
    fun noAddressIsNoTelemetry() {
        assertSame(TelemetryBuildValues.NONE, TelemetryBuildValues.parse(null, null, null))
        assertSame(TelemetryBuildValues.NONE, TelemetryBuildValues.parse("  ", "example.org", "k1:$key32"))
        assertFalse(TelemetryBuildValues.NONE.enabled)
    }

    @Test
    fun httpAddressFailsTheBuild() {
        assertTrue(failure("http://t.example.org").contains("https://"))
        assertTrue(failure("t.example.org").contains("https://"))
        assertTrue(failure("ftp://t.example.org").contains("https://"))
    }

    @Test
    fun addressNeedsAHostAndNoPath() {
        assertTrue(failure("https://").contains("CROWN_TELEMETRY_URL"))
        assertTrue(failure("https://t.example.org/v1").contains("path"))
        assertTrue(failure("https://t.example.org/?a=1").contains("query"))
        assertTrue(failure("https://user:pw@t.example.org").contains("user"))
        assertTrue(failure("https://bad_host.example.org").contains("host"))
    }

    @Test
    fun messagesNeverRepeatTheValue() {
        val message = failure("http://secret-host.example.org")
        assertFalse(message.contains("secret-host"))
        assertTrue(message.contains("CROWN_TELEMETRY_URL"))
    }

    @Test
    fun addressIsNormalized() {
        assertEquals("https://t.example.org", TelemetryBuildValues.parse("HTTPS://T.Example.org/", "example.org", null).url)
        assertEquals("https://t.example.org:8443", TelemetryBuildValues.parse("https://t.example.org.:8443", "example.org", null).url)
        assertEquals("https://10.0.2.2:24100", TelemetryBuildValues.parse("https://10.0.2.2:24100", "10.0.2.2", null).url)
        assertEquals("https://[::1]:8443", TelemetryBuildValues.parse("https://[::1]:8443", "::1", null).url)
    }

    @Test
    fun domainsAreRequiredAndChecked() {
        assertTrue(failure("https://t.example.org", domains = null).contains("CROWN_TELEMETRY_DOMAINS"))
        assertTrue(failure("https://t.example.org", domains = " , ").contains("CROWN_TELEMETRY_DOMAINS"))
        assertTrue(failure("https://t.example.org", domains = "exa mple.org").contains("entry 1"))
        assertTrue(failure("https://t.example.org", domains = "example.org,пример.рф").contains("entry 2"))
        val values = TelemetryBuildValues.parse("https://t.example.org", " Example.org ,*.sub.example.net,.x.io,example.org,[::1],10.0.2.2", null)
        assertEquals("example.org,sub.example.net,x.io,::1,10.0.2.2", values.domains)
    }

    @Test
    fun keysAreAtMostTwoOf32Bytes() {
        val ok = TelemetryBuildValues.parse("https://t.example.org", "example.org", " k1:$key32 , k2:$key32= ")
        assertEquals("k1:$key32,k2:$key32", ok.keys)
        assertEquals("", TelemetryBuildValues.parse("https://t.example.org", "example.org", null).keys)
        assertTrue(failure("https://t.example.org", keys = "k1:$key32,k2:$key32,k3:$key32").contains("at most 2"))
        val short = Base64.getUrlEncoder().encodeToString(ByteArray(31))
        assertTrue(failure("https://t.example.org", keys = "k1:$short").contains("32 bytes"))
        assertTrue(failure("https://t.example.org", keys = key32).contains("kid:base64url"))
        assertTrue(failure("https://t.example.org", keys = "k1:a+b/").contains("base64url"))
        assertTrue(failure("https://t.example.org", keys = "k1:$key32,k1:$key32").contains("repeats"))
        assertTrue(failure("https://t.example.org", keys = "k 1:$key32").contains("kid"))
    }
}
