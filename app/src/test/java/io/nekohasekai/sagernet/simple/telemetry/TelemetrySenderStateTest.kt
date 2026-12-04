package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The sender's state in `telemetry.db` (add-proactive-telemetry C6, tasks 12.1-12.3): the route plan, the Retry-After
 * gate, the foreground gap, the status, and the Прощальная отправка (start with the flag, its event, cancel when a
 * subscription comes back, end after success or 7 days), run on a real SQLite.
 */
class TelemetrySenderStateTest {

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    private val t0 = 1_800_000_000_000L
    private val pairs = """[{"sub":"${"a".repeat(64)}","hwid":"TESTHWID00000001"}]"""

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("sender").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
        store.reconcile(true, pairs, t0)
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun now(t: Long) = TelemetryNow(t, t - t0 + 1000, 1)

    private fun event(n: Int, type: String = "t", t: Long = t0): QueuedEvent {
        val id = "%032x".format(n)
        return QueuedEvent(id, 1, t, now(t).mono, 1, JSONObject().put("id", id).put("type", type).toString())
    }

    // ------------------------------------------------------------------------------------------------ route

    @Test
    fun theRoutePlanFollowsTheDesign() {
        // Crown's VPN connected: core first, then direct.
        assertEquals(listOf(TelemetryPath.CORE, TelemetryPath.DIRECT), TelemetryPaths.plan(serviceConnected = true, foreignVpn = false, physical = true))
        // No physical network known: core only.
        assertEquals(listOf(TelemetryPath.CORE), TelemetryPaths.plan(serviceConnected = true, foreignVpn = false, physical = false))
        // Crown in proxy mode under another app's VPN: no direct attempt.
        assertEquals(listOf(TelemetryPath.CORE), TelemetryPaths.plan(serviceConnected = true, foreignVpn = true, physical = true))
        // Crown's VPN off: the default network only, never bound (also under another app's VPN).
        assertEquals(listOf(TelemetryPath.DEFAULT), TelemetryPaths.plan(serviceConnected = false, foreignVpn = false, physical = true))
        assertEquals(listOf(TelemetryPath.DEFAULT), TelemetryPaths.plan(serviceConnected = false, foreignVpn = true, physical = true))
    }

    @Test
    fun aForeignVpnIsAVpnThatIsNotCrowns() {
        assertTrue(TelemetryPaths.isForeignVpn(activeIsVpn = true, serviceConnected = false, vpnMode = true))
        assertTrue(TelemetryPaths.isForeignVpn(activeIsVpn = true, serviceConnected = true, vpnMode = false))
        assertFalse(TelemetryPaths.isForeignVpn(activeIsVpn = true, serviceConnected = true, vpnMode = true))
        assertFalse(TelemetryPaths.isForeignVpn(activeIsVpn = false, serviceConnected = false, vpnMode = true))
    }

    // ------------------------------------------------------------------------------------------------ gates and status

    @Test
    fun retryAfterHoldsAttemptsUntilItsMoment() {
        assertFalse(SenderState.mustWait(store, t0))
        SenderState.waitUntil(store, t0, 3600)
        assertTrue(SenderState.mustWait(store, t0 + 3_599_000))
        assertFalse(SenderState.mustWait(store, t0 + 3_600_000))
        // A clock that jumped back by more than a day does not hold sending for longer than a day.
        assertFalse(SenderState.mustWait(store, t0 - 2 * 86_400_000L))
    }

    @Test
    fun theForegroundTriggerWaitsAMinuteAfterAnAttempt() {
        assertTrue(SenderState.foregroundDue(store, t0))
        SenderState.finish(store, AttemptOutcome.NO_NETWORK, t0, delivered = false)
        assertFalse(SenderState.foregroundDue(store, t0 + 30_000))
        assertTrue(SenderState.foregroundDue(store, t0 + 61_000))
        assertTrue(SenderState.foregroundDue(store, t0 - 1))
    }

    @Test
    fun theStatusKeepsTheLastDeliveryAndTheLastFailure() {
        store.insert(event(1), now(t0))
        SenderState.finish(store, AttemptOutcome.DELIVERED, t0, delivered = true)
        SenderState.finish(store, AttemptOutcome.NO_NETWORK, t0 + 5000, delivered = false)
        val status = SenderState.status(store)
        assertEquals(t0, status.lastDeliveryT)
        assertEquals(t0 + 5000, status.lastAttemptT)
        assertEquals(AttemptOutcome.NO_NETWORK, status.lastOutcome)
        assertEquals(1L, status.waiting)
        assertTrue(status.enabled)
        assertFalse(status.farewell)
    }

    @Test
    fun theVersionOfOlderEventsIsRemembered() {
        SenderState.rememberVersion(store, 7, "1.2.3", "abcdef12")
        assertEquals("1.2.3" to "abcdef12", SenderState.version(store, 7))
        assertEquals("" to "", SenderState.version(store, 8))
    }

    @Test
    fun packetsGoByTheOldestVersion() {
        store.insert(QueuedEvent("%032x".format(1), 5, t0, 1000, 1, """{"id":"1","type":"t"}"""), now(t0))
        store.insert(QueuedEvent("%032x".format(2), 6, t0, 1000, 1, """{"id":"2","type":"t"}"""), now(t0))
        store.insert(QueuedEvent("%032x".format(3), 5, t0, 1000, 1, """{"id":"3","type":"t"}"""), now(t0))
        assertEquals(5L, store.oldestVersion())
        assertEquals(listOf("%032x".format(1), "%032x".format(3)), store.oldestOf(5, 500).map { it.id })
        assertEquals(setOf(5L, 6L), store.queuedVersions().toSet())
    }

    @Test
    fun aNewerSnapshotRemembersItsId() {
        SnapshotQueue.offer(store, "h1", now(t0)) { event(10, "settings_snapshot") }
        assertEquals("%032x".format(10), store.get(SnapshotQueue.KEY_ID))
        SnapshotQueue.offer(store, "h2", now(t0)) { event(11, "settings_snapshot") }
        assertEquals("%032x".format(11), store.get(SnapshotQueue.KEY_ID))
    }

    @Test
    fun queueDroppedTakesOffOnlyWhatItReports() {
        store.insert(event(1), now(t0))
        store.insert(event(2), now(t0))
        store.remove(listOf(store.oldest(1).single().seq), rejected = true)
        val reported = store.dropped()
        assertEquals(1L, reported.rejected)
        // A drop after the counters were read (the insert of `queue_dropped` itself filling the queue) stays counted.
        store.remove(listOf(store.oldest(1).single().seq), rejected = true)
        store.subtractDropped(reported)
        assertEquals(1L, store.dropped().rejected)
        store.subtractDropped(store.dropped())
        assertFalse(store.dropped().any)
    }

    @Test
    fun aRefusedQueueDroppedGivesItsCountsBack() {
        // 400/413 on a packet that carries `queue_dropped`: the counts it reported go out again with the next one.
        store.insert(event(1), now(t0))
        val body = JSONObject().put("id", "%032x".format(2)).put("type", SenderState.TYPE_QUEUE_DROPPED)
            .put("age", 3).put("overflow", 4).put("rejected", 5).toString()
        store.insert(QueuedEvent("%032x".format(2), 1, t0, now(t0).mono, 1, body), now(t0))
        val seqs = store.oldest(2).map { it.seq }
        val reaction = TelemetryProtocol.EventsReaction.Rejected(400, "bad_envelope")
        assertEquals(2, SenderState.applyEvents(store, seqs, reaction))
        assertEquals(TelemetryDropped(3, 4, 5 + 2), store.dropped())
        assertEquals(0L, store.size().first)
    }

    private fun attempt(t: Long, farewellId: Int = 90) =
        SenderState.openAttempt(store, now(t), 7, "1.2.3", "abcdef12") { event(farewellId, TelemetrySender.TYPE_FAREWELL, t) }

    @Test
    fun anAttemptDropsEventsOverSevenDaysOldBeforeSending() {
        // A week offline with :bg alive: no insert trimmed them, the attempt does (never sent, counted as age).
        store.insert(event(1), now(t0))
        store.insert(event(2, t = t0 + 2 * 86_400_000L), now(t0 + 2 * 86_400_000L))
        val gate = attempt(t0 + 8 * 86_400_000L)
        assertTrue(gate.enabled)
        assertFalse(store.contains("%032x".format(1)))
        assertTrue(store.contains("%032x".format(2)))
        assertEquals(1L, store.dropped().age)
        assertEquals("1.2.3" to "abcdef12", SenderState.version(store, 7))
    }

    @Test
    fun anAttemptBeforeTheFarewellEventQueuesItSoItIsNeverLost() {
        // X4: the flag went off (its transaction), then an attempt ran before onTelemetryOff queued the event, or the
        // process died in between. The attempt queues it, once; the late queueFarewell adds nothing.
        goOff()
        assertEquals(0L, store.size().first)
        val gate = attempt(t0 + 2000)
        assertTrue(gate.farewell && gate.farewellQueued)
        assertTrue(store.contains("%032x".format(90)))
        assertFalse(attempt(t0 + 3000, farewellId = 91).farewellQueued)
        assertFalse(SenderState.queueFarewell(store, event(92, TelemetrySender.TYPE_FAREWELL)))
        assertEquals(1L, store.size().first)
        // Sent and the farewell over: a late queueFarewell after its end adds nothing either.
        assertTrue(SenderState.endFarewell(store))
        assertFalse(SenderState.queueFarewell(store, event(93, TelemetrySender.TYPE_FAREWELL)))
        assertFalse(attempt(t0 + 4000, farewellId = 94).farewellQueued)
        assertEquals(0L, store.size().first)
    }

    @Test
    fun anAttemptWithTelemetryOffStoresNothing() {
        goOff()
        SenderState.endFarewell(store)
        val gate = attempt(t0 + 5000)
        assertFalse(gate.enabled || gate.farewell || gate.farewellQueued)
        assertTrue(store.keysWithPrefix(SenderState.KEY_VERSION_PREFIX).isEmpty())
        assertEquals(0L, store.size().first)
    }

    @Test
    fun anExpiredFarewellQueuesNoEvent() {
        goOff(t0)
        assertFalse(attempt(t0 + SenderState.FAREWELL_MS + 1).farewellQueued)
        assertEquals(0L, store.size().first)
    }

    // ------------------------------------------------------------------------------------------------ farewell

    private fun goOff(t: Long = t0 + 1000): TelemetryTransition = store.reconcile(false, null, t)

    @Test
    fun theLastOwnSubscriptionGoingStartsTheFarewellWithThePairsKept() {
        store.insert(event(1), now(t0))
        assertEquals(TelemetryTransition.OFF, goOff())
        assertTrue(SenderState.farewellPending(store))
        assertEquals(pairs, store.pairs())
        // The queue is sent by the farewell, not dropped.
        assertEquals(1L, store.size().first)
        // Its event is the one written with telemetry off; ordinary events are not.
        assertTrue(SenderState.queueFarewell(store, event(2, "farewell")))
        assertFalse("only one farewell event", SenderState.queueFarewell(store, event(3, "farewell")))
        assertEquals(TelemetryStore.Insert.OFF, store.insert(event(4), now(t0)))
        assertEquals(2L, store.size().first)
    }

    @Test
    fun aSubscriptionComingBackCancelsTheFarewellAndKeepsTheQueue() {
        store.insert(event(1), now(t0))
        goOff()
        SenderState.queueFarewell(store, event(2, "farewell"))
        assertEquals(TelemetryTransition.ON, store.reconcile(true, pairs, t0 + 2000))
        assertFalse(SenderState.farewellPending(store))
        assertNull(store.get(SenderState.KEY_FAREWELL_ID))
        assertFalse("the unsent farewell event is gone", store.contains("%032x".format(2)))
        assertTrue("the queue stays", store.contains("%032x".format(1)))
        // A farewell event cannot come after the return either.
        assertFalse(SenderState.queueFarewell(store, event(3, "farewell")))
    }

    @Test
    fun theEndOfTheFarewellClearsTheQueuePairsAndStatusButNotTheFile() {
        store.insert(event(1), now(t0))
        SenderState.finish(store, AttemptOutcome.DELIVERED, t0, delivered = true)
        SenderState.waitUntil(store, t0, 60)
        SenderState.rememberVersion(store, 1, "1.0", "c")
        store.remove(listOf(store.oldest(1).single().seq), rejected = true)
        store.insert(event(5), now(t0))
        goOff()
        SenderState.queueFarewell(store, event(2, "farewell"))
        assertTrue(SenderState.endFarewell(store))
        assertEquals(0L, store.size().first)
        assertNull(store.pairs())
        assertFalse(store.dropped().any)
        val status = SenderState.status(store)
        assertNull(status.lastAttemptT)
        assertNull(status.lastDeliveryT)
        assertFalse(status.farewell)
        assertFalse(SenderState.mustWait(store, t0))
        assertTrue(store.keysWithPrefix(SenderState.KEY_VERSION_PREFIX).isEmpty())
        // The flag stays reconciled (off): the file is the same.
        assertTrue(store.reconciled())
        assertFalse(store.enabled())
        // Nothing to end twice, and nothing ends while telemetry is on.
        assertFalse(SenderState.endFarewell(store))
        store.reconcile(true, pairs, t0 + 5000)
        assertFalse(SenderState.endFarewell(store))
    }

    @Test
    fun theFarewellExpiresAfterSevenDays() {
        goOff(t0)
        assertFalse(SenderState.farewellExpired(store, t0 + SenderState.FAREWELL_MS))
        assertTrue(SenderState.farewellExpired(store, t0 + SenderState.FAREWELL_MS + 1))
    }

    @Test
    fun removingOneOfSeveralOwnSubscriptionsIsNoFarewell() {
        val one = """[{"sub":"${"b".repeat(64)}","hwid":"TESTHWID00000001"}]"""
        assertEquals(TelemetryTransition.NONE, store.reconcile(true, one, t0 + 1000))
        assertFalse(SenderState.farewellPending(store))
    }

    @Test
    fun storedPairsParseBack() {
        assertEquals(listOf(TelemetryIdentity("a".repeat(64), "TESTHWID00000001")), TelemetryProtocol.parsePairs(pairs))
        assertTrue(TelemetryProtocol.parsePairs(null).isEmpty())
        assertTrue(TelemetryProtocol.parsePairs("not json").isEmpty())
    }
}
