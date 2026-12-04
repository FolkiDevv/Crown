package io.nekohasekai.sagernet.simple.telemetry

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The queue of `telemetry.db` on a real SQLite (add-proactive-telemetry C2, tasks 8.1, 8.2, 8.4; ADR 0004). */
class TelemetryStoreTest {

    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    private val day = 24L * 60 * 60 * 1000
    private val now = TelemetryNow(t = 1_800_000_000_000L, mono = 30 * day, boot = 7)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("telemetry").toFile()
        file = File(dir, "telemetry.db")
        sql = JdbcSql(file)
        store = TelemetryStore(sql).apply { create() }
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun on() = assertEquals(TelemetryTransition.ON, store.reconcile(true, "[]"))

    private fun event(id: String, body: String = """{"id":"$id"}""", t: Long = now.t, mono: Long = now.mono, boot: Int = now.boot) =
        QueuedEvent(id, vc = 42, t = t, mono = mono, boot = boot, body = body)

    private fun bodyOf(bytes: Int) = "x".repeat(bytes)

    @Test
    fun aReconciliationAlwaysLeavesTheFlagWritten() {
        // A new file has no flag: TelemetryDb reconciles such a file on open. "Off" is written too, so it is done once.
        assertFalse(store.reconciled())
        assertEquals(TelemetryTransition.NONE, store.reconcile(false, null))
        assertTrue(store.reconciled())
        assertFalse(store.enabled())
        on()
        assertTrue(store.reconciled())
    }

    @Test
    fun aForeignSchemaFailsTheCheck() {
        store.check()
        JdbcSql(File(dir, "foreign.db")).use { foreign ->
            foreign.execute("CREATE TABLE `queue` (`x` INTEGER)")
            foreign.execute("CREATE TABLE `state` (`key` TEXT, `value` TEXT)")
            val failed = runCatching { TelemetryStore(foreign).check() }.isFailure
            assertTrue(failed)
        }
    }

    @Test
    fun nothingIsQueuedWhileTelemetryIsOff() {
        assertEquals(TelemetryStore.Insert.OFF, store.insert(event("a"), now))
        assertEquals(0L, store.size().first)
        on()
        assertEquals(TelemetryStore.Insert.QUEUED, store.insert(event("a"), now))
        assertEquals(TelemetryTransition.OFF, store.reconcile(false, null))
        assertEquals(TelemetryStore.Insert.OFF, store.insert(event("b"), now))
        assertEquals(1L, store.size().first)
    }

    @Test
    fun aRepeatedIdIsIgnored() {
        on()
        assertEquals(TelemetryStore.Insert.QUEUED, store.insert(event("same", body = "one"), now))
        assertEquals(TelemetryStore.Insert.DUPLICATE, store.insert(event("same", body = "two"), now))
        val rows = store.oldest(10)
        assertEquals(1, rows.size)
        assertEquals("one", rows[0].body)
        assertEquals(42L, rows[0].vc)
    }

    @Test
    fun seqKeepsCountingAfterRowsAreRemoved() {
        on()
        store.insert(event("a"), now)
        store.insert(event("b"), now)
        store.clearQueue()
        store.insert(event("c"), now)
        assertEquals(3L, store.oldest(1).single().seq)
    }

    @Test
    fun anEventOver64KibIsRejectedAndCounted() {
        on()
        assertEquals(TelemetryStore.Insert.QUEUED, store.insert(event("max", body = bodyOf(64 * 1024)), now))
        assertEquals(TelemetryStore.Insert.TOO_BIG, store.insert(event("big", body = bodyOf(64 * 1024 + 1)), now))
        // UTF-8 bytes count, not characters.
        assertEquals(TelemetryStore.Insert.TOO_BIG, store.insert(event("utf", body = "я".repeat(32 * 1024 + 1)), now))
        assertEquals(1L, store.size().first)
        assertEquals(TelemetryDropped(0, 0, 2), store.dropped())
    }

    @Test
    fun sevenDaysCountByElapsedRealtimeInTheSameBoot() {
        on()
        // Same boot: elapsedRealtime decides, a wall clock set back or forward does not.
        store.insert(event("old-mono", mono = now.mono - 7 * day - 1, t = now.t), now)
        store.insert(event("fresh-mono", mono = now.mono - 6 * day, t = now.t - 30 * day), now)
        // Another boot or an unknown one: the wall clock decides.
        store.insert(event("old-boot", boot = 6, mono = now.mono, t = now.t - 7 * day - 1), now)
        store.insert(event("fresh-boot", boot = 6, mono = 0, t = now.t - 6 * day), now)
        store.insert(event("old-unknown", boot = -1, mono = now.mono, t = now.t - 8 * day), now)
        val ids = store.oldest(10).map { it.id }
        assertEquals(listOf("fresh-mono", "fresh-boot"), ids)
        assertEquals(TelemetryDropped(age = 3, overflow = 0, rejected = 0), store.dropped())
    }

    @Test
    fun trimAgeDropsWhatAgedSinceItWasQueued() {
        on()
        store.insert(event("a"), now)
        val later = TelemetryNow(now.t + 8 * day, now.mono + 8 * day, now.boot)
        assertEquals(1, store.trimAge(later))
        assertEquals(0L, store.size().first)
        assertEquals(1L, store.dropped().age)
    }

    @Test
    fun theOldestGoAbove5000Events() {
        on()
        store.transaction { for (i in 1..5003) store.insert(event("e$i"), now) }
        assertEquals(5000L, store.size().first)
        assertEquals("e4", store.oldest(1).single().id)
        assertEquals(TelemetryDropped(0, 3, 0), store.dropped())
    }

    @Test
    fun theOldestGoAbove5MiB() {
        on()
        // 80 events of 64 KiB are exactly 5 MiB; the 81st pushes the first out.
        for (i in 1..81) store.insert(event("e$i", body = bodyOf(64 * 1024)), now)
        val (rows, bytes) = store.size()
        assertEquals(80L, rows)
        assertEquals(5L * 1024 * 1024, bytes)
        assertEquals("e2", store.oldest(1).single().id)
        assertEquals(1L, store.dropped().overflow)
    }

    @Test
    fun overflowCutKeepsTheNewestWithinBothLimits() {
        val rows = listOf(5L to 10, 4L to 10, 3L to 10, 2L to 10, 1L to 10)
        assertNull(TelemetryStore.overflowCut(rows, 5, 50))
        assertEquals(2L, TelemetryStore.overflowCut(rows, 3, 1000))
        assertEquals(3L, TelemetryStore.overflowCut(rows, 10, 25))
        assertEquals(5L, TelemetryStore.overflowCut(rows, 0, 1000))
    }

    @Test
    fun removedRowsCountAsRejectedOnlyWhenRefused() {
        on()
        for (i in 1..4) store.insert(event("e$i"), now)
        val seqs = store.oldest(4).map { it.seq }
        assertEquals(2, store.remove(seqs.take(2)))
        assertEquals(2, store.remove(seqs.drop(2), rejected = true))
        assertEquals(TelemetryDropped(0, 0, 2), store.takeDropped())
        assertEquals(TelemetryDropped(0, 0, 0), store.dropped())
        assertFalse(store.dropped().any)
    }

    @Test
    fun theFlagFollowsTheOwnSubscriptions() {
        assertEquals(TelemetryTransition.NONE, store.reconcile(false, null))
        assertFalse(store.enabled())
        assertEquals(TelemetryTransition.ON, store.reconcile(true, """[{"sub":"a","hwid":"h"}]"""))
        assertTrue(store.enabled())
        assertEquals(TelemetryTransition.NONE, store.reconcile(true, """[{"sub":"b","hwid":"h"}]"""))
        assertEquals("""[{"sub":"b","hwid":"h"}]""", store.pairs())
        // The last own subscription goes: off, the pairs stay for the farewell.
        assertEquals(TelemetryTransition.OFF, store.reconcile(false, null))
        assertFalse(store.enabled())
        assertEquals("""[{"sub":"b","hwid":"h"}]""", store.pairs())
        // It comes back during the farewell: on again.
        assertEquals(TelemetryTransition.ON, store.reconcile(true, """[{"sub":"b","hwid":"h"}]"""))
    }

    @Test
    fun twoProcessesWritingAtOnceLoseNothing() {
        on()
        JdbcSql(file).use { second ->
            // Two tight loops of 300 write transactions: SQLite's busy handler does not queue waiters, so on a loaded
            // machine one connection can lose every gap of the other's loop for longer than the device's 2.5 s and get
            // SQLITE_BUSY. What is checked here is that no write is lost or doubled, not how long a starved writer waits.
            for (connection in listOf(sql, second)) connection.execute("PRAGMA busy_timeout=60000")
            val other = TelemetryStore(second)
            val pool = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            val a = pool.submit { start.await(); for (i in 1..300) store.insert(event("ui-$i"), now) }
            val b = pool.submit { start.await(); for (i in 1..300) other.insert(event("bg-$i"), now) }
            start.countDown()
            a.get(60, TimeUnit.SECONDS)
            b.get(60, TimeUnit.SECONDS)
            pool.shutdown()
            assertEquals(600L, store.size().first)
            assertEquals(600L, other.size().first)
        }
    }

    @Test
    fun ofTwoReconciliationsAtOnceOnlyOneTurnsTelemetryOn() {
        repeat(20) { round ->
            store.reconcile(false, null)
            JdbcSql(file).use { second ->
                val other = TelemetryStore(second)
                val pool = Executors.newFixedThreadPool(2)
                val start = CountDownLatch(1)
                val a = pool.submit<TelemetryTransition> { start.await(); store.reconcile(true, "[]") }
                val b = pool.submit<TelemetryTransition> { start.await(); other.reconcile(true, "[]") }
                start.countDown()
                val results = listOf(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS))
                pool.shutdown()
                assertEquals("round $round: $results", 1, results.count { it == TelemetryTransition.ON })
            }
        }
    }
}
