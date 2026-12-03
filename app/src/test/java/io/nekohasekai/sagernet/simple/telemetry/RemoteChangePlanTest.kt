package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.simple.telemetry.RemoteChangePlan.Lists
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure part of applying a change: the split tunnel onto the simple lists, the status, `skipped`, the notification. */
class RemoteChangePlanTest {

    private val all = { _: String -> true }
    private val smart = Lists("smart", selected = listOf("org.a"), bypass = listOf("org.bank"))
    private val apps = Lists(RemoteChangePlan.MODE_APPS, selected = listOf("org.a", "org.b"), bypass = listOf("org.bank"))

    @Test
    fun theSplitInEffect() {
        assertEquals(RemoteSplit(true, true, listOf("org.bank")), RemoteChangePlan.split(smart))
        assertEquals(RemoteSplit(false, true, emptyList()), RemoteChangePlan.split(smart.copy(bypass = emptyList())))
        assertEquals(RemoteSplit(true, false, listOf("org.a", "org.b")), RemoteChangePlan.split(apps))
    }

    @Test
    fun offEmptiesTheBypassListAndLeavesOnlySelected() {
        val off = RemoteSettings(split = RemoteSplit(enabled = false, bypass = null, packages = null))
        assertEquals(Lists("smart", listOf("org.a"), emptyList()), RemoteChangePlan.apply(smart, off, all).lists)
        assertEquals(Lists(RemoteChangePlan.MODE_AUTO, listOf("org.a", "org.b"), emptyList()), RemoteChangePlan.apply(apps, off, all).lists)
    }

    @Test
    fun throughTheVpnOnlyIsTheAppsMode() {
        val only = RemoteSettings(split = RemoteSplit(enabled = true, bypass = false, packages = listOf("org.c")))
        assertEquals(Lists(RemoteChangePlan.MODE_APPS, listOf("org.c"), listOf("org.bank")), RemoteChangePlan.apply(smart, only, all).lists)
    }

    @Test
    fun bypassReplacesTheBypassListAndLeavesTheAppsMode() {
        val bypass = RemoteSettings(split = RemoteSplit(enabled = true, bypass = true, packages = listOf("org.x")))
        assertEquals(Lists("smart", listOf("org.a"), listOf("org.x")), RemoteChangePlan.apply(smart, bypass, all).lists)
        assertEquals(Lists(RemoteChangePlan.MODE_AUTO, listOf("org.a", "org.b"), listOf("org.x")), RemoteChangePlan.apply(apps, bypass, all).lists)
    }

    @Test
    fun theModeOfTheSameChangeComesAfterTheSplit() {
        val both = RemoteSettings(trafficMode = "whitelist", split = RemoteSplit(enabled = true, bypass = false, packages = listOf("org.c")))
        assertEquals("whitelist", RemoteChangePlan.apply(smart, both, all).lists.mode)
    }

    @Test
    fun missingSplitFieldsKeepTheirValue() {
        val onlyPackages = RemoteSettings(split = RemoteSplit(enabled = null, bypass = null, packages = listOf("org.y")))
        assertEquals(Lists(RemoteChangePlan.MODE_APPS, listOf("org.y"), listOf("org.bank")), RemoteChangePlan.apply(apps, onlyPackages, all).lists)
    }

    @Test
    fun packagesNotInstalledAreDroppedAndMakeItPartiallySkipped() {
        val s = RemoteSettings(split = RemoteSplit(enabled = true, bypass = true, packages = listOf("org.here", "org.gone")))
        val applied = RemoteChangePlan.apply(smart, s, installed = { it == "org.here" })
        assertEquals(listOf("org.here"), applied.lists.bypass)
        assertEquals(listOf("org.gone"), applied.dropped)
        assertEquals(RemoteChangePlan.PARTIALLY_SKIPPED, RemoteChangePlan.status(applied.dropped, emptyMap()))
        assertEquals(listOf("org.gone"), RemoteChangePlan.skipped(applied.dropped, emptyMap()))
    }

    @Test
    fun statusAndSkipped() {
        val off = mapOf(RemoteChangeCheck.RECONNECT to RemoteChangePlan.SERVICE_OFF, RemoteChangeCheck.UPDATE_SUBSCRIPTION to RemoteChangePlan.STARTED)
        assertEquals(RemoteChangePlan.APPLIED, RemoteChangePlan.status(emptyList(), off))
        assertEquals(listOf("reconnect:service_off"), RemoteChangePlan.skipped(emptyList(), off))
        val log = mapOf(RemoteChangeCheck.SEND_LOG to RemoteChangePlan.UNAVAILABLE, RemoteChangeCheck.RUN_REPAIR to RemoteChangePlan.STARTED)
        assertEquals(RemoteChangePlan.PARTIALLY_SKIPPED, RemoteChangePlan.status(emptyList(), log))
        assertEquals(listOf("send_log:unavailable"), RemoteChangePlan.skipped(emptyList(), log))
    }

    @Test
    fun noNotificationForOnlyTheLogAndTheSubscriptionUpdate() {
        val quiet = listOf(RemoteAction(RemoteChangeCheck.UPDATE_SUBSCRIPTION), RemoteAction(RemoteChangeCheck.SEND_LOG))
        assertFalse(RemoteChangePlan.notifies(emptyList(), quiet))
        assertTrue(RemoteChangePlan.notifies(listOf("mtu"), quiet))
        assertTrue(RemoteChangePlan.notifies(emptyList(), quiet + RemoteAction(RemoteChangeCheck.RECONNECT)))
    }

    @Test
    fun resultIdsAreStableAndShaped() {
        val id = RemoteChangePlan.resultEventId("9b2e4c6a-1d3f-4a5b-8c7d-9e0f1a2b3c4d")
        assertEquals(id, RemoteChangePlan.resultEventId("9b2e4c6a-1d3f-4a5b-8c7d-9e0f1a2b3c4d"))
        assertTrue(id.matches(Regex("[0-9a-f]{32}")))
        val wrapper = RemoteChangePlan.wrapperId(TelemetryProtocol.SignedChange("t1", "e30=", "x"))
        assertTrue(wrapper.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
    }
}
