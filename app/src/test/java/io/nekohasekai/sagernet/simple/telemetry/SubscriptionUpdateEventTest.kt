package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.outbound.`import`.ImportReport
import io.nekohasekai.sagernet.outbound.`import`.ParseReport
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * `subscription_update` from reference inputs (add-proactive-telemetry C4, tasks 10.3, 10.4): an error by its kind, parse
 * issues by kind and count only — no message, no item name, no `value`.
 */
class SubscriptionUpdateEventTest {

    private val sub = "a".repeat(64)
    private val secretValue = "vless://0d4c1c2e-0000-4000-8000-123456789abc@203.0.113.77:8443"

    @Test
    fun parseGroupsByKindAndCountOnly() {
        val report = ImportReport()
        val message = "Unknown value \"$secretValue\""
        report.add(ParseReport("vless://203.0.113.77:8443 #Foreign DE", true, listOf(Issue(Severity.Warning, "port", message, secretValue))))
        report.add(ParseReport("vless://203.0.113.78:8443 #Foreign FI", true, listOf(Issue(Severity.Warning, "port", message, secretValue))))
        report.add(ParseReport("Own SE-3", false, listOf(Issue(Severity.Error, "uuid", "Not a UUID.", secretValue))))
        val groups = report.issueGroups().map { SubscriptionUpdateEvent.Group(it.severity, it.field, it.count) }
        val json = SubscriptionUpdateEvent.fields(sub, "manual", SubscriptionOutcome.OK, 830, 12, 10, null, groups)
        val text = json.toString()
        for (trace in listOf("203.0.113", "8443", "0d4c1c2e", "vless", "Foreign", "Own SE-3", "Unknown value", "Not a UUID")) {
            assertFalse("$trace leaked: $text", trace in text)
        }
        assertEquals("ok", json.getString("outcome"))
        assertEquals(12, json.getInt("received"))
        assertEquals(10, json.getInt("admitted"))
        assertFalse(json.has("locale"))
        assertJson("""{"severity":"warning","field":"port","count":2}""", json.getJSONArray("parse_groups").getJSONObject(0))
        assertJson("""{"severity":"error","field":"uuid","count":1}""", json.getJSONArray("parse_groups").getJSONObject(1))
    }

    @Test
    fun sameKindAndFieldIsOneGroup() {
        val report = ImportReport()
        report.add(ParseReport("a", true, listOf(Issue(Severity.Warning, "port", "Port out of range.", "1"))))
        report.add(ParseReport("b", false, listOf(Issue(Severity.Error, "uuid", "Not a UUID.", "x"))))
        report.add(ParseReport("c", true, listOf(Issue(Severity.Warning, "port", "Port is not a number.", "y"))))
        report.add(ParseReport("d", true, listOf(Issue(Severity.Warning, "port", "Port out of range.", "2"))))
        val groups = report.issueGroups().map { Triple(it.severity, it.field, it.count) }
        assertEquals(listOf(Triple("warning", "port", 3), Triple("error", "uuid", 1)), groups)
    }

    @Test
    fun failedFetchByKindOnly() {
        val json = SubscriptionUpdateEvent.fields(sub, "auto", SubscriptionOutcome.FETCH_FAILED, 10_000, null, null, "timeout", emptyList())
        assertJson("""{"sub":"$sub","trigger":"auto","outcome":"fetch_failed","duration_ms":10000,"error_kind":"timeout"}""", json)
    }

    @Test
    fun errorKinds() {
        val marker = " - server replied: "
        val tooLarge = "Response larger than "
        assertEquals("http_403", SubscriptionUpdateEvent.errorKind("Error transferring 10.0.2.2:24201$marker" + "403 Forbidden", marker, tooLarge, false))
        assertEquals("too_large", SubscriptionUpdateEvent.errorKind("Response larger than 16 MB", marker, tooLarge, false))
        assertEquals("timeout", SubscriptionUpdateEvent.errorKind("timeout", marker, tooLarge, false))
        assertEquals("dns", SubscriptionUpdateEvent.errorKind("Unable to resolve host \"x\": No address associated", marker, tooLarge, false))
        assertEquals("tls", SubscriptionUpdateEvent.errorKind("SSL handshake aborted", marker, tooLarge, false))
        assertEquals("web_page", SubscriptionUpdateEvent.errorKind(null, marker, tooLarge, true))
        assertEquals("other", SubscriptionUpdateEvent.errorKind("weird", marker, tooLarge, false))
    }

    @Test
    fun triggers() {
        assertEquals("first", SubscriptionUpdateEvent.trigger("Report", true, false))
        assertEquals("manual", SubscriptionUpdateEvent.trigger("Diff", true, false))
        assertEquals("manual", SubscriptionUpdateEvent.trigger("Log", true, false))
        assertEquals("auto", SubscriptionUpdateEvent.trigger("Log", false, false))
        assertEquals("repair", SubscriptionUpdateEvent.trigger("Log", true, true))
    }
}
