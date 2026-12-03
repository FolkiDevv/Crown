package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.outbound.`import`.ImportReport
import io.nekohasekai.sagernet.outbound.`import`.ParseReport
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** `subscription_update` from reference inputs (add-proactive-telemetry C4, tasks 10.3, 10.4): no `value` of a parse issue. */
class SubscriptionUpdateEventTest {

    private val sub = "a".repeat(64)
    private val secretValue = "vless://0d4c1c2e-0000-4000-8000-123456789abc@203.0.113.77:8443"

    @Test
    fun parseGroupsCarryNamesNeverValues() {
        val report = ImportReport()
        report.add(ParseReport("Own NL-1", true, listOf(Issue(Severity.Warning, "port", "Must be a port number.", secretValue))))
        report.add(ParseReport("Own FI-2", true, listOf(Issue(Severity.Warning, "port", "Must be a port number.", secretValue))))
        report.add(ParseReport("Own SE-3", false, listOf(Issue(Severity.Error, "uuid", "Not a UUID.", secretValue))))
        val groups = report.issueGroups().map { SubscriptionUpdateEvent.Group(it.severity, it.field, it.message, it.count, it.sources) }
        val json = SubscriptionUpdateEvent.fields(
            sub, "manual", SubscriptionOutcome.OK, 830, 12, 10, null, null, "ru-RU", groups,
        )
        val text = json.toString()
        for (trace in listOf("203.0.113.77", "8443", "0d4c1c2e", "vless")) assertFalse("$trace leaked: $text", trace in text)
        assertEquals("ok", json.getString("outcome"))
        assertEquals(12, json.getInt("received"))
        assertEquals(10, json.getInt("admitted"))
        assertEquals("ru-RU", json.getString("locale"))
        val first = json.getJSONArray("parse_groups").getJSONObject(0)
        assertEquals("warning", first.getString("severity"))
        assertEquals(2, first.getInt("count"))
        assertEquals("""["Own NL-1","Own FI-2"]""", first.getJSONArray("examples").toString())
        assertEquals("error", json.getJSONArray("parse_groups").getJSONObject(1).getString("severity"))
    }

    @Test
    fun failedFetchWithoutGroups() {
        val json = SubscriptionUpdateEvent.fields(
            sub, "auto", SubscriptionOutcome.FETCH_FAILED, 10_000, null, null, "timeout", "t".repeat(400), "en", emptyList(),
        )
        assertEquals("""fetch_failed""", json.getString("outcome"))
        assertEquals(300, json.getString("error_text").length)
        assertFalse(json.has("parse_groups"))
        assertFalse(json.has("locale"))
        assertFalse(json.has("received"))
    }

    @Test
    fun errorTextLosesTheLink() {
        val url = "https://panel.example.org/sub/0d4c1c2e9f"
        val text = "Error transferring $url - server replied: 403 Forbidden"
        val scrubbed = SubscriptionUpdateEvent.scrub(text, url)!!
        assertEquals("Error transferring <url> - server replied: 403 Forbidden", scrubbed)
        assertFalse("0d4c1c2e" in SubscriptionUpdateEvent.scrub("failed: $url/extra and vless://x@203.0.113.77:8443", null)!!)
        assertFalse("203.0.113.77" in SubscriptionUpdateEvent.scrub("failed: vless://x@203.0.113.77:8443", null)!!)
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
