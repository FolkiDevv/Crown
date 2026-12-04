package io.nekohasekai.sagernet.simple.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The telemetry's one address rule: scheme and host only when unambiguous, else only "set". */
class TelemetryAddressTest {

    private fun parts(text: String) = TelemetryAddress.parts(text)

    @Test
    fun credentialsAUrlParserWouldReadAsTheHostAreNeverReported() {
        // A password of digits and '/': a URL parser reads "user" as the host, "1234" as the port.
        assertNull(parts("https://Zq7user:1234/a/b@dns-secret.example.test/q"))
        assertNull(parts("https://Zq7user:/a/b@dns-secret.example.test/q"))
        assertNull(parts("https://u:pw@dns.example.org/secret-token-1234"))
        assertNull(parts("https://u:p@[2001:db8::1]:8443/q"))
    }

    @Test
    fun anyAtOrPercentEncodedAtIsOnlySet() {
        assertNull(parts("https://dns.example/gh/repo@release/x"))
        assertNull(parts("https://dns.example/q?u=a@b"))
        assertNull(parts("https://dns.example/q#a@b"))
        assertNull(parts("https://al%40ice:pw.dns.example/q"))
        assertNull(parts("https://dns.example/q%40x"))
        // A user name alone.
        assertNull(parts("alice@dns.example"))
        assertNull(parts("https://alice@dns.example"))
        // Other percent-encoding in the path is fine.
        assertEquals("https" to "dns.example", parts("https://dns.example/a%20b"))
    }

    @Test
    fun whitespaceControlAndNonAsciiAreOnlySet() {
        assertNull(parts("https://al ice:pw/dns.example"))
        assertNull(parts("https://dns.example/q\tx"))
        assertNull(parts("https://dns.example/q\u0000"))
        // U+212A KELVIN SIGN lowercases to an ASCII 'k': a look-alike of "key.example".
        assertNull(parts("https://Key.example/dns-query"))
        assertNull(parts("https://dns.exаmple/dns-query"))
        // IDN: only its punycode form.
        assertNull(parts("https://пример.рф/dns-query"))
        assertEquals("https" to "xn--e1afmkfd.xn--p1ai", parts("https://xn--e1afmkfd.xn--p1ai/dns-query"))
    }

    @Test
    fun hostsMustBePlain() {
        assertEquals("tls" to "2001:db8::1", parts("tls://[2001:db8::1]:853"))
        assertEquals(null to "2001:db8::1", parts("2001:db8::1"))
        assertNull(parts("https://[fe80::1%25wlan0]/q"))
        assertNull(parts("https://[fe80::1%wlan0]/q"))
        assertNull(parts("fe80::1%wlan0"))
        assertEquals("https" to "dns.example", parts("https://DNS.Example./dns-query"))
        assertNull(parts("dns_under.example"))
        assertNull(parts("https://alice:pa"))
        assertNull(parts("https://[2001:db8::1]x"))
        assertEquals(null to "8.8.8.8", parts("8.8.8.8"))
        // Port, path, query and fragment are never reported.
        assertEquals("https" to "dns.example", parts("https://dns.example:8443/dns-query?x=1#f"))
    }

    @Test
    fun eventForm() {
        assertJson("""{"scheme":"https","host":"dns.example"}""", TelemetryAddress.json("https://dns.example/q"))
        assertJson("""{"host":"1.1.1.1"}""", TelemetryAddress.json("1.1.1.1"))
        assertJson("""{"set":true}""", TelemetryAddress.json("https://Zq7user:1234/a/b@dns-secret.example.test/q"))
        // A list of servers is not one address.
        assertJson("""{"set":true}""", TelemetryAddress.json("https://a.example/dns-query\nhttps://b.example"))
        assertJson("""{"set":false}""", TelemetryAddress.json(" "))
    }
}
