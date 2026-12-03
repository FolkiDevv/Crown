package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Nothing that happened before telemetry went on is queued (add-proactive-telemetry C3b, after.md Note 1): the
 * switch-on moment is stored with the flag; an exit record's death or an event file from before it is refused like
 * telemetry off. On a real SQLite.
 */
class TelemetryOnSinceTest {

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore
    private lateinit var files: TelemetryEventFiles

    private val t0 = 1_800_000_000_000L
    private var ids = 0

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("on-since").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
        files = TelemetryEventFiles(File(dir, "telemetry-events"))
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun now(t: Long) = TelemetryNow(t, mono = t - t0 + 1000, boot = 1)

    private fun event(t: Long) = TelemetryEvent(
        "%032x".format(++ids), "crash", "bg", t, now(t).mono, 1, vc = 20, fields = JSONObject().put("kind", "native"),
    )

    /** What TelemetryQueue.moveFiles does with each file (the queue is always available here). */
    private fun moveFiles(nowWall: Long) = files.drain(nowWall) { text ->
        val queued = TelemetryEvent.fromFile(text) ?: return@drain true
        store.insert(queued, now(nowWall), happenedAt = queued.t)
        true
    }

    private fun queued(): Long = store.size().first

    @Test
    fun theSwitchOnMomentIsStoredWithTheFlag() {
        assertEquals(TelemetryTransition.NONE, store.reconcile(false, null, nowWall = t0))
        assertNull(store.onSince())
        assertEquals(TelemetryTransition.ON, store.reconcile(true, "[]", nowWall = t0 + 1000))
        assertEquals(t0 + 1000, store.onSince())
        // Staying on keeps the moment.
        assertEquals(TelemetryTransition.NONE, store.reconcile(true, "[]", nowWall = t0 + 5000))
        assertEquals(t0 + 1000, store.onSince())
        // Off and on again: a new moment.
        assertEquals(TelemetryTransition.OFF, store.reconcile(false, null, nowWall = t0 + 9000))
        assertEquals(TelemetryTransition.ON, store.reconcile(true, "[]", nowWall = t0 + 20_000))
        assertEquals(t0 + 20_000, store.onSince())
    }

    @Test
    fun aDeathBeforeTheSwitchOnIsNotQueued() {
        store.reconcile(true, "[]", nowWall = t0)
        // The death of an exit record read after the switch-on (after.md row 16): refused like telemetry off.
        assertEquals(TelemetryStore.Insert.OFF, store.insert(event(t0 + 30_000).queued(), now(t0 + 30_000), happenedAt = t0 - 6000))
        assertEquals(0L, queued())
        // A death from the time telemetry was on: queued once.
        val death = event(t0 + 40_000).queued()
        assertEquals(TelemetryStore.Insert.QUEUED, store.insert(death, now(t0 + 40_000), happenedAt = t0 + 1000))
        assertEquals(TelemetryStore.Insert.DUPLICATE, store.insert(death, now(t0 + 41_000), happenedAt = t0 + 1000))
        // A live event is never cut, even with the clock set back before the switch-on.
        assertEquals(TelemetryStore.Insert.QUEUED, store.insert(event(t0 - 3_600_000).queued(), now(t0 - 3_600_000)))
        assertEquals(2L, queued())
    }

    @Test
    fun anEventFileWrittenBeforeTheSwitchOnIsDeleted() {
        store.reconcile(false, null, nowWall = t0)
        // A Java crash while telemetry was off, its file still there when the subscription becomes own.
        files.write("a", event(t0 + 1000).fileText())
        store.reconcile(true, "[]", nowWall = t0 + 60_000)
        // A crash after the switch-on.
        val after = event(t0 + 70_000)
        files.write("b", after.fileText())
        assertEquals(2, moveFiles(t0 + 80_000))
        assertEquals(0, files.count())
        assertEquals(1L, queued())
        assertEquals(after.id, store.oldest(10).single().id)
    }

    @Test
    fun aNewFileWithAnOwnSubscriptionStartsCountingAtItsCreation() {
        // A re-created telemetry.db: its first reconciliation (TelemetryDb onNewFile) switches it on now.
        files.write("old", event(t0 - 1000).fileText())
        assertEquals(TelemetryTransition.ON, store.reconcile(true, "[]", nowWall = t0))
        moveFiles(t0 + 1000)
        assertEquals(0L, queued())
        assertEquals(0, files.count())
    }

    @Test
    fun aFileSwitchedOnByAnOlderBuildCutsNothing() {
        // `enabled` set by a build without `on_since`: the update must not drop what is waiting.
        store.put(TelemetryStore.KEY_ENABLED, "1")
        assertNull(store.onSince())
        assertEquals(TelemetryStore.Insert.QUEUED, store.insert(event(t0).queued(), now(t0), happenedAt = 0L))
    }
}
