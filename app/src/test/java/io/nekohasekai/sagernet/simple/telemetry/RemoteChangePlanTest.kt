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

    /**
     * Probe FAIL (telemetry-c7-3): `traffic_mode: apps` with no app chosen stayed «Авто» on the device while the result
     * said `applied`. Now it is not applied, and the result says so.
     */
    @Test
    fun theAppsModeWithNoAppIsNotAppliedAndSaysSo() {
        val auto = Lists(RemoteChangePlan.MODE_AUTO, selected = emptyList(), bypass = listOf("org.bank"))
        val applied = RemoteChangePlan.apply(auto, RemoteSettings(trafficMode = RemoteChangePlan.MODE_APPS), all)
        assertEquals(auto, applied.lists)
        assertEquals(listOf("traffic_mode:no_apps"), applied.unapplied)
        assertEquals(RemoteChangePlan.PARTIALLY_SKIPPED, RemoteChangePlan.status(applied.dropped, emptyMap(), applied.unapplied))
        assertEquals(listOf("traffic_mode:no_apps"), RemoteChangePlan.skipped(applied.dropped, emptyMap(), applied.unapplied))
        // With apps chosen it applies as before.
        val withApps = RemoteChangePlan.apply(smart, RemoteSettings(trafficMode = RemoteChangePlan.MODE_APPS), all)
        assertEquals(RemoteChangePlan.MODE_APPS, withApps.lists.mode)
        assertEquals(emptyList<String>(), withApps.unapplied)
    }

    /** The same for a split tunnel «through the VPN only» whose every package is missing (or an empty list). */
    @Test
    fun aSplitThatLeavesNoAppForTheAppsModeKeepsTheListsInEffect() {
        val gone = RemoteSettings(split = RemoteSplit(enabled = true, bypass = false, packages = listOf("org.gone")))
        val applied = RemoteChangePlan.apply(smart, gone, installed = { false })
        assertEquals(smart, applied.lists)
        assertEquals(listOf("org.gone"), applied.dropped)
        assertEquals(listOf("split_tunnel:no_apps"), applied.unapplied)
        assertEquals(listOf("org.gone", "split_tunnel:no_apps"), RemoteChangePlan.skipped(applied.dropped, emptyMap(), applied.unapplied))
        // From «Только выбранные» with apps: the mode and its list stay; the mode is in effect, so only the split is
        // reported (review r4 S2).
        val empty = RemoteSettings(split = RemoteSplit(enabled = null, bypass = null, packages = emptyList()), trafficMode = RemoteChangePlan.MODE_APPS)
        val fromApps = RemoteChangePlan.apply(apps, empty, all)
        assertEquals(apps, fromApps.lists)
        assertEquals(listOf("split_tunnel:no_apps"), fromApps.unapplied)
        // Another mode in the same change: the empty list is fine (nothing asks for «Только выбранные»).
        val other = RemoteChangePlan.apply(apps, RemoteSettings(split = RemoteSplit(null, false, emptyList()), trafficMode = "smart"), all)
        assertEquals(Lists("smart", emptyList(), listOf("org.bank")), other.lists)
        assertEquals(emptyList<String>(), other.unapplied)
    }

    /** Probe minor (telemetry-c7-3): a rejected copy's result never has the event id of the applied result. */
    @Test
    fun aRejectedResultNeverHasTheAppliedResultsEventId() {
        val id = "9b2e4c6a-1d3f-4a5b-8c7d-000000000001"
        val reasons = listOf(RemoteChangeCheck.BAD_SIGNATURE, RemoteChangeCheck.EXPIRED, RemoteChangeCheck.INVALID_VALUE)
        val ids = reasons.map { RemoteChangePlan.rejectedEventId(it, id) }
        assertFalse(RemoteChangePlan.resultEventId(id) in ids)
        assertEquals(reasons.size, ids.toSet().size)
        assertTrue(ids.all { it.length == 32 })
    }

    /** One app swapped for another: the history row says the list changed instead of «1 → 1». */
    @Test
    fun aSwapWithTheSameCountIsMarkedReplaced() {
        val one = RemoteSplit(enabled = true, bypass = true, packages = listOf("org.bank"))
        val other = RemoteSplit(enabled = true, bypass = true, packages = listOf("org.mail"))
        val (before, after) = RemoteChangePlan.splitRow(one, other)
        assertFalse(before.has("replaced"))
        assertTrue(after.optBoolean("replaced"))
        assertEquals(1, after.getInt("count"))
        // Same apps in another order, or another number of apps: no mark.
        val two = RemoteSplit(enabled = true, bypass = true, packages = listOf("org.bank", "org.mail"))
        assertFalse(RemoteChangePlan.splitRow(two, two.copy(packages = listOf("org.mail", "org.bank"))).second.has("replaced"))
        assertFalse(RemoteChangePlan.splitRow(one, two).second.has("replaced"))
        assertFalse(RemoteChangePlan.splitRow(one, one.copy(bypass = false, packages = listOf("org.mail"))).second.has("replaced"))
    }
}
