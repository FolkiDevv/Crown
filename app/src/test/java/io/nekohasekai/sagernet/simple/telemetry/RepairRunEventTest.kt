package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.simple.repair.Finding
import io.nekohasekai.sagernet.simple.repair.FixChange
import io.nekohasekai.sagernet.simple.repair.FixKind
import io.nekohasekai.sagernet.simple.repair.RepairStep
import io.nekohasekai.sagernet.simple.repair.RepairValues
import io.nekohasekai.sagernet.simple.repair.RepairVerdict
import io.nekohasekai.sagernet.simple.repair.ServersSummary
import io.nekohasekai.sagernet.simple.repair.SkipReason
import io.nekohasekai.sagernet.simple.repair.StepResult
import io.nekohasekai.sagernet.simple.repair.StepStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `repair_run` from reference results (add-proactive-telemetry C4, tasks 10.3, 10.4): no `note`, no exception message,
 * no address, foreign servers only in the counters, `days_left` only for own subscriptions.
 */
class RepairRunEventTest {

    private val ownId = 11L
    private val foreignId = 22L
    private val servers: (Long) -> ServerInfo = { id ->
        when (id) {
            ownId -> ServerInfo(true, "Own NL-1")
            else -> ServerInfo(false, "Foreign DE 203.0.113.77")
        }
    }
    private val secretNote = "connect to 203.0.113.77:8443 failed: foreign.example.net refused"

    private fun results(): Map<RepairStep, StepResult> = linkedMapOf(
        RepairStep.INTERNET to StepResult.ok(values = mapOf(RepairValues.REACHED to 3L, RepairValues.ASKED to 3L, "secret" to 7L)),
        RepairStep.CLOCK to StepResult.skipped(SkipReason.ERROR, note = "IOException: $secretNote"),
        RepairStep.DNS_DIRECT to StepResult(
            StepStatus.FAIL, setOf(Finding.DNS_NO_ANSWER), note = secretNote, elapsedMs = 2500,
            rolledBack = listOf(FixKind.DIRECT_DNS_WHITELISTED),
        ),
        RepairStep.SUBSCRIPTION to StepResult(
            StepStatus.WARN, setOf(Finding.SUBSCRIPTION_ENDS_SOON), values = mapOf(RepairValues.DAYS_LEFT to 2L),
        ),
        RepairStep.SERVERS to StepResult(
            StepStatus.FIXED, setOf(Finding.CURRENT_SERVER_DOWN), fix = FixKind.SWITCHED_SERVER,
            fixChange = FixChange("server", foreignId.toString(), ownId.toString()),
            servers = ServersSummary(
                total = 2, answering = 1, whitelistTotal = 0, whitelistAnswering = 0, chosenId = ownId,
                currentAnswers = false, delays = mapOf(ownId to 140, foreignId to null),
            ),
        ),
        RepairStep.DNS_VPN to StepResult(
            StepStatus.OK, undoneFix = FixKind.VPN_DNS_ALTERNATIVE,
            // A private DoH address: its token in the user info and the path.
            fixChange = FixChange("remote DNS", "https://u:pw@dns.example.org/secret-token-1234", "tls://1.1.1.1"),
        ),
    )

    private fun assertNoSecret(json: JSONObject) {
        val text = json.toString()
        for (trace in listOf("203.0.113.77", "8443", "foreign.example.net", "Foreign DE", "refused", "secret")) {
            assertFalse("$trace leaked: $text", trace in text)
        }
    }

    @Test
    fun foreignSubscriptionRun() {
        val verdict = RepairVerdict.Fixed(listOf(RepairStep.SERVERS to FixKind.SWITCHED_SERVER))
        val json = RepairRunEvent.fields("user", results(), verdict, stopped = false, subscriptionsOwn = false, server = servers)
        assertNoSecret(json)
        assertEquals("user", json.getString("trigger"))
        assertEquals("fixed", json.getString("verdict"))
        assertEquals("switched_server", json.getJSONArray("fixes").getString(0))
        val steps = (0 until json.getJSONArray("steps").length()).map { json.getJSONArray("steps").getJSONObject(it) }
            .associateBy { it.getString("step") }
        assertJson("""{"reached":3,"asked":3}""", steps.getValue("INTERNET").getJSONObject("values"))
        val clock = steps.getValue("CLOCK")
        assertEquals("error", clock.getString("skip_reason"))
        assertEquals("IOException", clock.getString("error_class"))
        assertEquals(2500, steps.getValue("DNS_DIRECT").getLong("elapsed_ms"))
        // C7: the fixes tried and put back; a step without any has no field.
        assertEquals("direct_dns_whitelisted", steps.getValue("DNS_DIRECT").getJSONArray("fixes_rolled_back").getString(0))
        assertFalse(steps.getValue("INTERNET").has("fixes_rolled_back"))
        val subscription = steps.getValue("SUBSCRIPTION")
        assertEquals("foreign", subscription.getString("subscription"))
        assertFalse(subscription.has("values"))
        val serversStep = steps.getValue("SERVERS")
        assertJson("""{"foreign":true}""", serversStep.getJSONObject("fix_change").getJSONObject("before"))
        assertJson("""{"name":"Own NL-1"}""", serversStep.getJSONObject("fix_change").getJSONObject("after"))
        assertEquals(2, serversStep.getJSONObject("counts").getInt("total"))
        val own = serversStep.getJSONArray("own_servers")
        assertEquals(1, own.length())
        assertJson("""{"name":"Own NL-1","ok":true,"ms":140}""", own.getJSONObject(0))
        val dns = steps.getValue("DNS_VPN")
        assertEquals("vpn_dns_alternative", dns.getString("fix"))
        assertTrue(dns.getBoolean("fix_undone"))
        // User info in the DNS link: only set; a plain one by scheme and host.
        assertJson("""{"set":true}""", dns.getJSONObject("fix_change").getJSONObject("before"))
        assertJson("""{"scheme":"tls","host":"1.1.1.1"}""", dns.getJSONObject("fix_change").getJSONObject("after"))
    }

    @Test
    fun ownSubscriptionKeepsDaysLeft() {
        val json = RepairRunEvent.fields("user", results(), RepairVerdict.CauseFound(RepairVerdict.Cause.CLOCK), false, true, servers)
        assertEquals("cause_found", json.getString("verdict"))
        assertEquals("clock", json.getString("cause"))
        val subscription = (0 until json.getJSONArray("steps").length()).map { json.getJSONArray("steps").getJSONObject(it) }
            .first { it.getString("step") == "SUBSCRIPTION" }
        assertEquals("own", subscription.getString("subscription"))
        assertEquals(2, subscription.getJSONObject("values").getInt("days_left"))
    }

    @Test
    fun verdicts() {
        fun verdictOf(verdict: RepairVerdict?, stopped: Boolean = false) =
            RepairRunEvent.fields("user", results(), verdict, stopped, false, servers).getString("verdict")
        assertEquals("nothing_found", verdictOf(RepairVerdict.Unknown(nothingFound = true)))
        assertEquals("not_checked", verdictOf(RepairVerdict.Unknown(nothingFound = true, notChecked = true)))
        assertEquals("unknown", verdictOf(RepairVerdict.Unknown(nothingFound = false, notChecked = true)))
        assertEquals("stopped", verdictOf(null, stopped = true))
    }
}
