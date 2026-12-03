package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The claim of a remote change on a real SQLite file (the same statements as `sager_net.db` on the device): applied
 * once, never half, also when two processes race for it; `last_n` per HWID, also after a backup moves to a device
 * with another HWID; a known id or an `n` not above `last_n` is not taken again.
 */
class RemoteChangeStoreTest {

    private lateinit var dir: File
    private val open = ArrayList<JdbcSql>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("remote").toFile()
    }

    @After
    fun tearDown() {
        open.forEach { runCatching { it.close() } }
        dir.deleteRecursively()
    }

    private fun store(name: String = "sager.db"): RemoteChangeStore =
        RemoteChangeStore(JdbcSql(File(dir, name)).also { open.add(it) }).also { it.ensure() }

    private fun change(id: Int, n: Long, hwid: String = "HWID-A") = RemoteChange(
        id = "00000000-0000-4000-8000-%012d".format(id), n = n, sub = "s".repeat(64), hwid = hwid,
        iat = 0, exp = 0, kid = "t1", settings = RemoteSettings(mtu = 1400), actions = emptyList(),
    )

    private fun record() = JSONObject().put("settings", JSONObject())

    @Test
    fun aClaimStoresTheRowAndLastN() {
        val s = store()
        assertTrue(s.claim(change(1, 5), now = 1000, leaseMs = 600_000) { record() })
        assertEquals(5L, s.lastN("HWID-A"))
        assertTrue(s.known(change(1, 5).id))
        val row = s.row(change(1, 5).id)!!
        assertTrue(row.pending)
        assertEquals(601_000L, row.leaseUntil)
    }

    @Test
    fun replayOfAKnownIdOrALowerOrEqualNIsNotClaimed() {
        val s = store()
        assertTrue(s.claim(change(1, 5), 1000, 1000) { record() })
        var writes = 0
        assertFalse(s.claim(change(1, 9), 2000, 1000) { writes++; record() })
        assertFalse(s.claim(change(2, 5), 2000, 1000) { writes++; record() })
        assertFalse(s.claim(change(3, 4), 2000, 1000) { writes++; record() })
        assertEquals(0, writes)
        assertTrue(s.claim(change(4, 6), 2000, 1000) { record() })
        assertEquals(6L, s.lastN("HWID-A"))
    }

    @Test
    fun aFailedWriteLeavesNothing() {
        val s = store()
        runCatching { s.claim(change(1, 5), 1000, 1000) { error("settings write failed") } }
        assertEquals(0L, s.lastN("HWID-A"))
        assertFalse(s.known(change(1, 5).id))
        assertTrue(s.claim(change(1, 5), 1000, 1000) { record() })
    }

    @Test
    fun lastNIsPerHwidAlsoAfterABackupMovesToAnotherDevice() {
        val a = store("a.db")
        assertTrue(a.claim(change(1, 40, hwid = "HWID-A"), 1000, 1000) { record() })
        open.forEach { it.close() }
        open.clear()
        // The auto-backup carries the whole database to a new phone with another HWID.
        File(dir, "a.db").copyTo(File(dir, "b.db"))
        val b = store("b.db")
        assertEquals(40L, b.lastN("HWID-A"))
        assertEquals(0L, b.lastN("HWID-B"))
        // The backend counts n per HWID: the new phone's first change (n = 1) is not a replay.
        assertTrue(b.claim(change(2, 1, hwid = "HWID-B"), 2000, 1000) { record() })
        // A request with both pairs gets the lower last_n.
        assertEquals(1L, b.lastNFor(listOf("HWID-A", "HWID-B")))
        assertEquals(0L, b.lastNFor(emptyList()))
    }

    @Test
    fun twoProcessesRacingForOneChangeApplyItOnce() {
        store("race.db")
        repeat(20) { round ->
            val first = store("race.db")
            val second = store("race.db")
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            var writes = 0
            val lock = Any()
            val claims = listOf(first, second).map { s ->
                pool.submit<Boolean> {
                    start.await()
                    s.claim(change(1000 + round, 100L + round), 1000, 1000) { synchronized(lock) { writes++ }; record() }
                }
            }
            start.countDown()
            val results = claims.map { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals("round $round: $results", 1, results.count { it })
            assertEquals(1, writes)
        }
        assertEquals(119L, store("race.db").lastN("HWID-A"))
    }

    @Test
    fun aStaleLeaseIsTakenOverByOneProcessOnly() {
        val s = store("lease.db")
        val other = store("lease.db")
        assertTrue(s.claim(change(1, 5), now = 1000, leaseMs = 500) { record() })
        assertEquals(emptyList<String>(), s.stale(now = 1200))
        assertEquals(listOf(change(1, 5).id), s.stale(now = 2000))
        assertNotNull(s.takeOver(change(1, 5).id, now = 2000, leaseMs = 500))
        assertNull(other.takeOver(change(1, 5).id, now = 2000, leaseMs = 500))
        s.update(change(1, 5).id, record(), RemoteChangeStore.DONE, 0)
        assertEquals(emptyList<String>(), s.stale(now = 10_000))
        assertNull(other.takeOver(change(1, 5).id, now = 10_000, leaseMs = 500))
    }

    @Test
    fun historyKeepsTheNewestHundredAndNeverAPendingRow() {
        val s = store()
        for (i in 1..105) {
            val c = change(i, i.toLong())
            assertTrue(s.claim(c, now = i * 1000L, leaseMs = 1000) { record() })
            if (i != 3) s.update(c.id, record(), RemoteChangeStore.DONE, 0)
        }
        val rows = s.history()
        assertEquals(RemoteChangeStore.MAX_ROWS + 1, rows.size)
        assertEquals(105L, rows.first().n)
        assertTrue(rows.any { it.n == 3L && it.pending })
        assertFalse(rows.any { it.n == 4L })
        // last_n is not the history: it stays at the highest n.
        assertEquals(105L, s.lastN("HWID-A"))
    }

    /**
     * The trade-off of the own subscriptions' interval: it is cleared after the claim (through GroupRepo, outside the
     * transaction). A death between the claim and that step leaves the global value written and the row pending; the
     * first sync after the lease runs the effects again (the clear among them) and the actions without a result.
     */
    @Test
    fun aDeathAfterTheClaimRepeatsTheIntervalClearAndOnlyTheActionsLeft() {
        val s = store("resume.db")
        val c = change(1, 5)
        val record = JSONObject()
            .put("settings", org.json.JSONArray().put(JSONObject().put("key", "sub_auto_update").put("before", -30).put("after", 120)))
            .put("actions", RemoteChangePlan.actionsJson(listOf(RemoteAction(RemoteChangeCheck.UPDATE_SUBSCRIPTION), RemoteAction(RemoteChangeCheck.RECONNECT))))
            .put("results", JSONObject())
        assertTrue(s.claim(c, now = 1000, leaseMs = 600_000) { record })

        // Death 1: right after the commit. Nothing resumes inside the lease (the claiming process may still be at it).
        assertEquals(emptyList<String>(), s.stale(now = 1000 + 599_000))
        val first = s.takeOver(c.id, now = 1000 + 600_001, leaseMs = 600_000)!!
        RemoteChangePlan.remaining(first.record).let {
            assertTrue(it.effects)
            assertTrue(it.ownIntervals)
            assertEquals(listOf("update_subscription", "reconnect"), it.actions)
        }

        // The resumed run ends its effects and the first action, then dies too.
        first.record.put("effects", true)
        first.record.getJSONObject("results").put("update_subscription", RemoteChangePlan.STARTED)
        s.update(c.id, first.record, RemoteChangeStore.PENDING, 601_001 + 600_000)
        val second = s.takeOver(c.id, now = 601_001 + 600_001, leaseMs = 600_000)!!
        RemoteChangePlan.remaining(second.record).let {
            assertFalse(it.effects)
            assertFalse(it.ownIntervals)
            assertEquals(listOf("reconnect"), it.actions)
        }

        // Done: nothing is resumed again.
        second.record.getJSONObject("results").put("reconnect", RemoteChangePlan.SERVICE_OFF)
        s.update(c.id, second.record, RemoteChangeStore.DONE, 0)
        assertEquals(emptyList<String>(), s.stale(now = Long.MAX_VALUE / 2))
        assertEquals(5L, s.lastN("HWID-A"))
    }
}
