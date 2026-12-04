package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * When a Снимок настроек is queued (add-proactive-telemetry C5, task 11.2): a new hash, or a day without changes; the
 * comparison and the insert in one transaction of `telemetry.db`, run on a real SQLite.
 */
class SnapshotQueueTest {

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    private val day = SnapshotQueue.DAY_MS
    private val t0 = 1_800_000_000_000L
    private val ids = java.util.concurrent.atomic.AtomicInteger()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("snapshot").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
        store.reconcile(true, "[]")
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun now(t: Long) = TelemetryNow(t, mono = t - t0 + 1000, boot = 1)

    private fun offer(hash: String, t: Long, target: TelemetryStore = store): SnapshotQueue.Outcome =
        SnapshotQueue.offer(target, hash, now(t)) {
            val id = "%032x".format(ids.incrementAndGet())
            QueuedEvent(id, 1, t, now(t).mono, 1, JSONObject().put("id", id).put("type", "settings_snapshot").put("hash", hash).toString())
        }

    private fun queued(): Long = store.size().first

    @Test
    fun theFirstSnapshotIsQueued() {
        assertEquals(SnapshotQueue.Outcome.QUEUED, offer("a", t0))
        assertEquals(1L, queued())
        assertEquals("a", store.get(SnapshotQueue.KEY_HASH))
        assertEquals(t0.toString(), store.get(SnapshotQueue.KEY_AT))
    }

    @Test
    fun anUnchangedSnapshotWaitsADay() {
        offer("a", t0)
        assertEquals(SnapshotQueue.Outcome.UNCHANGED, offer("a", t0 + day - 1))
        assertEquals(1L, queued())
        assertEquals(SnapshotQueue.Outcome.QUEUED, offer("a", t0 + day))
        assertEquals(2L, queued())
        // The day counts from the last one queued.
        assertEquals(SnapshotQueue.Outcome.UNCHANGED, offer("a", t0 + day + 1000))
    }

    @Test
    fun aChangeIsQueuedAtOnce() {
        offer("a", t0)
        assertEquals(SnapshotQueue.Outcome.QUEUED, offer("b", t0 + 1))
        assertEquals(SnapshotQueue.Outcome.UNCHANGED, offer("b", t0 + 2))
        assertEquals(2L, queued())
    }

    @Test
    fun aClockGoneBackQueuesAgain() {
        offer("a", t0)
        assertEquals(SnapshotQueue.Outcome.QUEUED, offer("a", t0 - 60_000))
    }

    @Test
    fun nothingIsQueuedOrRememberedWhileOff() {
        store.reconcile(false, null)
        assertEquals(SnapshotQueue.Outcome.OFF, offer("a", t0))
        assertEquals(0L, queued())
        assertEquals(null, store.get(SnapshotQueue.KEY_HASH))
    }

    @Test
    fun forgettingQueuesTheNextOne() {
        offer("a", t0)
        SnapshotQueue.forget(store)
        assertEquals(SnapshotQueue.Outcome.QUEUED, offer("a", t0 + 1))
    }

    @Test
    fun telemetryGoingOnForgetsTheLastSnapshotInItsOwnTransaction() {
        offer("a", t0)
        store.reconcile(own = false, pairs = null)
        assertEquals(TelemetryTransition.ON, store.reconcile(own = true, pairs = "[]"))
        assertEquals(null, store.get(SnapshotQueue.KEY_HASH))
        assertEquals(SnapshotQueue.Outcome.QUEUED, offer("a", t0 + 1))
        // Staying on keeps it.
        store.reconcile(own = true, pairs = "[]")
        assertEquals(SnapshotQueue.Outcome.UNCHANGED, offer("a", t0 + 2))
    }

    @Test
    fun aTooBigEventIsNotRemembered() {
        val outcome = SnapshotQueue.offer(store, "a", now(t0)) {
            QueuedEvent("f".repeat(32), 1, t0, 1000, 1, "x".repeat(TelemetryStore.MAX_EVENT_BYTES + 1))
        }
        assertEquals(SnapshotQueue.Outcome.TOO_BIG, outcome)
        assertEquals(null, store.get(SnapshotQueue.KEY_HASH))
    }

    @Test
    fun dueRules() {
        assertTrue(SnapshotQueue.due(null, null, "a", t0))
        assertTrue(SnapshotQueue.due("a", null, "a", t0))
        assertFalse(SnapshotQueue.due("a", t0, "a", t0 + day - 1))
        assertTrue(SnapshotQueue.due("a", t0, "a", t0 + day))
        assertTrue(SnapshotQueue.due("a", t0, "b", t0))
    }

    /** UI and `:bg` check the same unchanged settings at once: one snapshot is queued, not two. */
    @Test
    fun twoProcessesQueueOneSnapshot() {
        val other = JdbcSql(File(dir, "telemetry.db"))
        val otherStore = TelemetryStore(other)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val results = listOf(store, otherStore).map { target ->
                pool.submit<SnapshotQueue.Outcome> {
                    start.await()
                    offer("same", t0, target)
                }
            }
            start.countDown()
            val outcomes = results.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, outcomes.count { it == SnapshotQueue.Outcome.QUEUED })
            assertEquals(1, outcomes.count { it == SnapshotQueue.Outcome.UNCHANGED })
            assertEquals(1L, queued())
        } finally {
            pool.shutdownNow()
            other.close()
        }
    }
}
